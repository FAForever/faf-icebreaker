package com.faforever.icebreaker.service

import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.subscription.BackPressureStrategy
import io.smallrye.mutiny.subscription.MultiEmitter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap

/**
 * The event streams open on this instance, and the events each of them gets.
 *
 * Each stream is registered before its subscription is announced. A broadcast operator could not guarantee that:
 * Mutiny's `broadcast()` signals the subscription downstream before it adds the subscriber, and it does not replay,
 * so an event that a peer sent in reaction to the announcement could be lost.
 */
class LocalEventSubscribers {
    private class Subscriber(
        val gameId: Long,
        val userId: Long,
        val emitter: MultiEmitter<in EventMessage>,
    ) {
        fun wants(event: EventMessage) = event.gameId == gameId &&
            (event.recipientId == userId || (event.recipientId == null && event.senderId != userId))
    }

    private val subscribers: MutableSet<Subscriber> = ConcurrentHashMap.newKeySet()

    /**
     * The events for [userId] in [gameId]: those addressed to the user, and those to everyone sent by someone else.
     * [onRegistered] runs once the stream is registered, so it can announce the subscription; if it throws or the
     * stage it returns fails, the stream fails at once, even with events waiting.
     * Up to [BUFFER_SIZE] events (and one in flight) wait for the client to request them (e.g. replies that arrive before the client's
     * first request); a stream that falls further behind fails, so a stalled connection cannot hold events without
     * limit. A stream is unregistered when it ends, whichever way.
     */
    fun subscribe(gameId: Long, userId: Long, onRegistered: () -> CompletionStage<*>): Multi<EventMessage> {
        val announcement = CompletableFuture<Void>()
        val events = Multi.createFrom().emitter<EventMessage>(
            { emitter ->
                val subscriber = Subscriber(gameId, userId, emitter)
                subscribers.add(subscriber)
                emitter.onTermination { subscribers.remove(subscriber) }
                try {
                    onRegistered().whenComplete { _, error ->
                        if (error != null) announcement.completeExceptionally(error) else announcement.complete(null)
                    }
                } catch (e: Exception) {
                    announcement.completeExceptionally(e)
                }
            },
            // The bounded buffer below always requests; the emitter itself holds nothing.
            BackPressureStrategy.ERROR,
        ).onOverflow().buffer(BUFFER_SIZE)
        // The announcement's outcome as a stream of no items: its failure fails the merged stream at once (an
        // emitter would only deliver it after the events it still holds), which cancels the events above.
        val announcementFailure = Uni.createFrom().completionStage(announcement).toMulti().filter { false }
            .map { it as EventMessage }
        // One request at a time: the merge must not prefetch from the events, or it would hold back more than the buffer.
        return Multi.createBy().merging().withRequests(1).streams(events, announcementFailure)
    }

    /** Hands [event] to every stream that wants it. */
    fun publish(event: EventMessage) {
        subscribers.forEach { if (it.wants(event)) it.emitter.emit(event) }
    }

    val size: Int
        get() = subscribers.size

    companion object {
        /** Events one stream may hold back while its client does not request them (a game has at most 16 players). */
        const val BUFFER_SIZE = 256
    }
}
