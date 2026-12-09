package com.faforever.icebreaker.service

import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.subscription.BackPressureStrategy
import io.smallrye.mutiny.subscription.MultiEmitter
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
     * stage it returns fails, the stream fails. Events that arrive before the subscriber requests them are buffered.
     */
    fun subscribe(gameId: Long, userId: Long, onRegistered: () -> CompletionStage<*>): Multi<EventMessage> = Multi.createFrom().emitter(
        { emitter ->
            val subscriber = Subscriber(gameId, userId, emitter)
            subscribers.add(subscriber)
            emitter.onTermination { subscribers.remove(subscriber) }
            try {
                onRegistered().whenComplete { _, error -> if (error != null) emitter.fail(error) }
            } catch (e: Exception) {
                emitter.fail(e)
            }
        },
        BackPressureStrategy.BUFFER,
    )

    /** Hands [event] to every stream that wants it. */
    fun publish(event: EventMessage) {
        subscribers.forEach { if (it.wants(event)) it.emitter.emit(event) }
    }

    val size: Int
        get() = subscribers.size
}
