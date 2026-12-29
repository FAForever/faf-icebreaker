package com.faforever.icebreaker.service.turn

import com.faforever.icebreaker.config.FafProperties
import com.faforever.icebreaker.persistence.TurnServerEntity
import com.faforever.icebreaker.persistence.TurnServerRepository
import com.faforever.icebreaker.security.getUserId
import com.faforever.icebreaker.service.Server
import com.faforever.icebreaker.service.Session
import com.faforever.icebreaker.service.SessionHandler
import com.faforever.icebreaker.service.hetzner.HetznerFirewallService
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private val LOG: Logger = LoggerFactory.getLogger(TurnSessionHandler::class.java)

@ApplicationScoped
class TurnSessionHandler(
    val fafProperties: FafProperties,
    val turnServerRepository: TurnServerRepository,
    val securityIdentity: SecurityIdentity,
    val hetznerFirewallService: HetznerFirewallService,
    val requestRegion: RequestRegion,
) : SessionHandler {
    // if you don't want to use it, leave the SQL table empty
    override val active = true

    @PostConstruct
    fun init() {
        LOG.info("TurnSessionHandler active: $active")
    }

    override fun createSession(id: String, userId: Long, clientIp: String): List<Session.Server> {
        val firewallSynced =
            try {
                registerClientAddress(id, userId, clientIp)
                true
            } catch (e: Exception) {
                LOG.warn("Failed to sync Hetzner firewall for session {}; omitting firewalled TURN servers", id, e)
                false
            }

        return findServersForRequest()
            // On firewall sync failure, the client's IP isn't whitelisted, so it can't
            // reach the firewalled servers. Omit those but keep the non-firewalled ones.
            .filter { firewallSynced || !it.hetznerFirewall }
            .map {
                val (tokenName, tokenSecret) = buildHmac(id, securityIdentity.getUserId(), it.presharedKey)
                Session.Server(
                    id = it.host,
                    username = tokenName,
                    credential = tokenSecret,
                    urls = buildUrls(turnServer = it),
                )
            }
    }

    override fun registerClientAddress(id: String, userId: Long, clientIp: String) =
        hetznerFirewallService.whitelistIpForSession(id, userId, clientIp)

    override fun deleteSession(id: String) = hetznerFirewallService.removeWhitelistsForSession(id)

    override fun deletePeerSession(id: String, userId: Long) = hetznerFirewallService.removeWhitelistForSessionUser(sessionId = id, userId = userId)

    override fun getIceServers() = findServersForRequest().map { Server(id = it.host, region = it.region) }

    /**
     * The active servers without those of other regions: they would be a detour, and the ICE adapters use
     * every server they get.
     */
    private fun findServersForRequest(): List<TurnServerEntity> = turnServerRepository
        .findActive()
        .filter { !requestRegion.isRegional(it.region) || requestRegion.isCurrent(it.region) }

    private fun buildHmac(
        sessionName: String,
        userId: Int,
        presharedKey: String,
    ): Pair<String, String> {
        val timestamp = System.currentTimeMillis() / 1000 + fafProperties.tokenLifetimeSeconds()
        val tokenName = "$timestamp:$userId-$sessionName"

        val secretKeySpec = SecretKeySpec(presharedKey.encodeToByteArray(), "HmacSHA1")
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(secretKeySpec)

        val tokenSecret =
            mac.doFinal(tokenName.encodeToByteArray()).let {
                Base64.getEncoder().encodeToString(it)
            }

        return tokenName to tokenSecret
    }

    private fun buildUrls(
        turnServer: TurnServerEntity,
    ): List<String> {
        val result = mutableListOf<String>()

        if (turnServer.stunPort != null) {
            result.add("stun://${turnServer.host}:${turnServer.stunPort}")
        }

        if (turnServer.turnUdpPort != null) {
            result.add("turn://${turnServer.host}:${turnServer.turnUdpPort}?transport=udp")
        }

        if (turnServer.turnTcpPort != null) {
            result.add("turn://${turnServer.host}:${turnServer.turnTcpPort}?transport=tcp")
        }

        if (turnServer.turnsTcpPort != null) {
            result.add("turns://${turnServer.host}:${turnServer.turnsTcpPort}?transport=tcp")
        }

        return result
    }
}
