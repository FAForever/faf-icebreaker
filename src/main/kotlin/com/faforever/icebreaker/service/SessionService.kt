package com.faforever.icebreaker.service

import com.faforever.icebreaker.config.FafProperties
import com.faforever.icebreaker.persistence.GameUserStatsEntity
import com.faforever.icebreaker.persistence.GameUserStatsRepository
import com.faforever.icebreaker.persistence.IceSessionEntity
import com.faforever.icebreaker.persistence.IceSessionRepository
import com.faforever.icebreaker.security.CurrentUserService
import com.faforever.icebreaker.security.getUserId
import com.faforever.icebreaker.service.loki.LokiService
import com.faforever.icebreaker.util.AsyncRunner
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.convertValue
import com.fasterxml.jackson.module.kotlin.readValue
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.scheduler.Scheduled
import io.quarkus.security.ForbiddenException
import io.quarkus.security.identity.SecurityIdentity
import io.smallrye.jwt.build.Jwt
import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.helpers.MultiEmitterProcessor
import io.smallrye.mutiny.infrastructure.Infrastructure
import io.smallrye.reactive.messaging.annotations.Blocking
import io.vertx.core.json.JsonObject
import jakarta.enterprise.inject.Instance
import jakarta.inject.Singleton
import jakarta.transaction.Transactional
import org.eclipse.microprofile.reactive.messaging.Channel
import org.eclipse.microprofile.reactive.messaging.Emitter
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.IOException
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicInteger

private val LOG: Logger = LoggerFactory.getLogger(SessionService::class.java)

// Events of one subscriber that may wait while its announcement is published (a game has at most 16 players).
private const val EVENT_BUFFER_SIZE = 256

@Singleton
class SessionService(
    sessionHandlers: Instance<SessionHandler>,
    private val fafProperties: FafProperties,
    private val iceSessionRepository: IceSessionRepository,
    private val gameUserStatsRepository: GameUserStatsRepository,
    private val securityIdentity: SecurityIdentity,
    private val currentUserService: CurrentUserService,
    private val objectMapper: ObjectMapper,
    @param:Channel("events-out")
    private val rabbitmqEventEmitter: Emitter<EventMessage>,
    private val lokiService: LokiService,
    private val clock: Clock,
    meterRegistry: MeterRegistry,
) {
    private val activeSessionHandlers = sessionHandlers.filter { it.active }
    private val localEventEmitter = MultiEmitterProcessor.create<EventMessage>()
    private val localEventBroadcast: Multi<EventMessage> = localEventEmitter.toMulti().broadcast().toAllSubscribers()

    /**
     * Number of currently active SSE event subscriptions (see [listenForEventMessages]).
     *
     * Exposed as the `icebreaker_sse_active_subscribers` gauge so we can watch for a
     * monotonically climbing subscriber count, which would confirm that disconnected clients
     * are not being released (see issue #134).
     */
    private val activeSubscriberCount =
        meterRegistry.gauge("icebreaker.sse.active_subscribers", AtomicInteger(0))!!

    fun buildToken(gameId: Long): String {
        val userId = securityIdentity.getUserId()

        return Jwt
            .subject(userId.toString())
            .claim(
                "ext",
                mapOf(
                    "roles" to listOf("USER"),
                    "gameId" to gameId,
                ),
            ).claim("scp", listOf("lobby"))
            .issuer(fafProperties.selfUrl())
            .audience(fafProperties.selfUrl())
            .expiresAt(clock.instant().plus(fafProperties.maxSessionLifeTimeHours(), ChronoUnit.HOURS))
            .sign()
    }

    @Deprecated(
        message = "Only remaining for java-ice-adapter compatibility",
        replaceWith = ReplaceWith("getSession"),
    )
    fun getServers(): List<Server> = activeSessionHandlers.flatMap { it.getIceServers() }

    /**
     * Creates a new session for [gameId]
     */
    fun getSession(gameId: Long): Session {
        requireGameAccess(gameId)

        val sessionId = buildSessionId(gameId)

        val currentUserId = currentUserService.requireCurrentUserId()
        val currentUserIp = currentUserService.getCurrentUserIp()
        val servers =
            activeSessionHandlers.flatMap { handler ->
                try {
                    handler.createSession(sessionId, currentUserId, currentUserIp)
                } catch (e: Exception) {
                    LOG.warn("Session handler {} failed to create a session; omitting its servers", handler::class.simpleName, e)
                    emptyList()
                }
            }

        AsyncRunner.runLater {
            try {
                persistSessionDetailsIfNecessary(gameId, sessionId)
            } catch (e: Exception) {
                LOG.warn("Unable to persist session details for game id $gameId and session id $sessionId", e)
            }
        }

        return Session(
            id = gameId.toString(),
            forceRelay = fafProperties.forceRelay(),
            servers = servers,
        )
    }

    /** Registers this request's observed client address for [gameId]. */
    fun registerClientAddress(gameId: Long) {
        requireGameAccess(gameId)

        val sessionId = buildSessionId(gameId)
        val currentUserId = currentUserService.requireCurrentUserId()
        val currentUserIp = currentUserService.getCurrentUserIp()

        persistSessionDetailsIfNecessary(gameId, sessionId)
        val failures = mutableListOf<Exception>()
        activeSessionHandlers.forEach { handler ->
            try {
                handler.registerClientAddress(sessionId, currentUserId, currentUserIp)
            } catch (e: Exception) {
                LOG.warn("Session handler {} failed to register client address for {}", handler::class.simpleName, sessionId, e)
                failures.add(e)
            }
        }
        if (failures.isNotEmpty()) {
            throw IOException("Failed to register client address with session handlers", failures.first()).apply {
                failures.drop(1).forEach { addSuppressed(it) }
            }
        }
    }

    @Transactional
    fun persistSessionDetailsIfNecessary(
        gameId: Long,
        sessionId: String,
    ) {
        if (!iceSessionRepository.existsByGameId(gameId)) {
            LOG.debug("Creating session for gameId $gameId")
            iceSessionRepository.persist(
                IceSessionEntity(
                    id = sessionId,
                    gameId = gameId,
                    createdAt = clock.instant(),
                ),
            )
        }
    }

    // The `delayed` parameter is an inelegant way to avoid a startup race where
    // the events-out channel isn't ready by the time Quarkus tries to run this method,
    // causing error messages when running the tests.
    // Tests disable the schedule and call this directly, as a concurrent run would race with them.
    @Scheduled(delayed = "10s", every = "\${session-cleanup-interval:10m}")
    fun cleanUpSessions() {
        val cleanupTime = clock.instant().minus(fafProperties.maxSessionLifeTimeHours(), ChronoUnit.HOURS)
        LOG.info("Cleaning up sessions older than $cleanupTime")
        iceSessionRepository
            .findByCreatedAtLesserThan(
                instant = cleanupTime,
            ).forEach { iceSession ->
                try {
                    if (closeSession(iceSession)) {
                        purgeSession(iceSession)
                    } else {
                        LOG.warn("Session {} could not be closed; retaining it for the next cleanup attempt", iceSession.id)
                    }
                } catch (e: Exception) {
                    LOG.warn("Failed to purge session {}; retaining it for the next cleanup attempt", iceSession.id, e)
                }
            }
    }

    @Incoming("game-result-in")
    @Blocking
    fun onGameResult(message: ByteArray) {
        // The lobby server publishes JSON without a content type, so the RabbitMQ connector
        // exposes the payload as raw bytes rather than a JsonObject.
        val gameResult =
            try {
                objectMapper.readValue<GameResultMessage>(message)
            } catch (e: IOException) {
                LOG.warn("Ignoring malformed game result message: {}", e.message)
                return
            }

        val gameId = gameResult.gameId

        val iceSession = iceSessionRepository.findByGameId(gameId)
        if (iceSession == null) {
            LOG.debug("No ICE session found for ended game {}", gameId)
            return
        }

        // Pioneer may flush buffered logs after the result event. Close external
        // resources now, but retain its local authorization state until scheduled cleanup.
        if (!closeSession(iceSession)) {
            LOG.warn("Session {} could not be closed after game {}; retaining it for scheduled cleanup", iceSession.id, gameId)
        }
    }

    fun listenForEventMessages(gameId: Long): Multi<EventMessage> {
        val userId = currentUserService.requireCurrentUserId()

        // Use Uni to wrap the blocking repository calls
        val userStatsUni = Uni.createFrom().item {
            gameUserStatsRepository.findByGameIdAndUserId(gameId = gameId, userId = userId)
        }.runSubscriptionOn(Infrastructure.getDefaultWorkerPool())

        // Use flatMap to reactively persist or increment stats
        return userStatsUni.onItem().transformToUni { gameUserStats ->
            if (gameUserStats != null) {
                // If gameUserStats exists update the stats
                Uni.createFrom().item {
                    gameUserStatsRepository.incrementConnectionAttempts(gameId = gameId, userId = userId)
                }
            } else {
                // If not, persist the new stats reactively
                Uni.createFrom().item {
                    gameUserStatsRepository.persist(
                        GameUserStatsEntity(
                            gameId = gameId,
                            userId = userId,
                        ),
                    )
                }
            }
        }.onItem().transformToMulti {
            localEventBroadcast
                .filter { event -> event.gameId == gameId && (event.recipientId == userId || (event.recipientId == null && event.senderId != userId)) }
                // Events that arrive while the announcement below is being published, before the client
                // requests any, wait here instead of being dropped by the hot broadcast.
                .onOverflow().buffer(EVENT_BUFFER_SIZE)
                // Announce the subscriber only once it receives the broadcast: the others react to the
                // ConnectedMessage at once (e.g. with an ICE offer), and the broadcast does not replay, so an
                // event sent before the subscription was lost. The stream starts once the announcement is
                // published, and fails if publishing fails, so the client reconnects and announces again.
                .onSubscription().call { _ ->
                    LOG.debug("Subscription to gameId $gameId events established")
                    Uni.createFrom().completionStage(
                        rabbitmqEventEmitter.send(ConnectedMessage(gameId = gameId, senderId = userId)),
                    )
                }
        }.onSubscription().invoke { _ ->
            val active = activeSubscriberCount.incrementAndGet()
            LOG.debug("Event subscriber added for gameId {} userId {}, active subscribers: {}", gameId, userId, active)
        }.onTermination().invoke { _, _ ->
            val active = activeSubscriberCount.decrementAndGet()
            LOG.debug("Event subscriber removed for gameId {} userId {}, active subscribers: {}", gameId, userId, active)
        }
    }

    fun onMessageReceived(gameId: Long, eventMessage: EventMessage) {
        check(eventMessage !is ConnectedMessage) {
            "ConnectedMessage is implicitly created and must not be sent by peers"
        }

        // Check messages for manipulation. We need to prevent cross-channel vulnerabilities.
        check(eventMessage.gameId == gameId) {
            "gameId $gameId from endpoint does not match gameId ${eventMessage.gameId} in candidateMessage"
        }

        val currentUserId = currentUserService.requireCurrentUserId()
        if (eventMessage.senderId != currentUserId) {
            throw ForbiddenException("Current user id $currentUserId from endpoint does not match sourceId ${eventMessage.senderId} in candidateMessage")
        }

        val sessionId = buildSessionId(gameId)
        if (eventMessage is PeerClosingMessage) {
            activeSessionHandlers.forEach { handler ->
                try {
                    handler.deletePeerSession(sessionId, currentUserId)
                } catch (e: Exception) {
                    LOG.warn("Session handler {} failed to delete peer session for {}; ignoring", handler::class.simpleName, sessionId, e)
                }
            }
        }

        rabbitmqEventEmitter.send(eventMessage)
    }

    @Incoming("events-in")
    fun onEventMessage(eventMessage: JsonObject) {
        LOG.debug("Received event message: {}", eventMessage)
        val parsedMessage = objectMapper.convertValue<EventMessage>(eventMessage.map)
        localEventEmitter.emit(parsedMessage)
    }

    fun onLogsPushed(gameId: Long, logs: List<LogMessage>) {
        val currentUserId = currentUserService.requireCurrentUserId()

        LOG.debug("Received logs for gameId {} from userId {}", gameId, currentUserId)

        if (gameUserStatsRepository.findByGameIdAndUserId(gameId = gameId, userId = currentUserId) == null) {
            LOG.error("User id {} is not connected to game id {}", currentUserId, gameId)
            throw ForbiddenException()
        }

        val estimatedLogsSize = objectMapper.writeValueAsString(logs).toByteArray().size
        gameUserStatsRepository.incrementLogBytesPushed(gameId, currentUserId, estimatedLogsSize)

        lokiService.forwardLogs(gameId = gameId, userId = currentUserId, logs = logs)
    }

    private fun closeSession(iceSession: IceSessionEntity): Boolean {
        LOG.debug("Closing session id {}", iceSession.id)
        var succeeded = true
        activeSessionHandlers.forEach { handler ->
            try {
                handler.deleteSession(iceSession.id)
            } catch (e: Exception) {
                succeeded = false
                LOG.warn("Session handler {} failed to delete session {}; retaining cleanup state", handler::class.simpleName, iceSession.id, e)
            }
        }

        return succeeded
    }

    private fun purgeSession(iceSession: IceSessionEntity) {
        gameUserStatsRepository.deleteByGameId(iceSession.gameId)
        // Cleanup can overlap across replicas, so make deletion idempotent.
        iceSessionRepository.delete("id = ?1", iceSession.id)
    }

    private fun requireGameAccess(gameId: Long) {
        // For compatibility reasons right now we only check on mismatch because general FAF JWT are still allowed
        // but have no implicit gameId attached
        securityIdentity.attributes["gameId"]?.takeIf { it != gameId }?.run {
            throw ForbiddenException("Not authorized to join game $gameId")
        }
    }

    private fun buildSessionId(gameId: Long) = "game/$gameId"
}
