package com.faforever.icebreaker.service

import io.smallrye.mutiny.helpers.test.AssertSubscriber
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture

class LocalEventSubscribersTest {
    private val subscribers = LocalEventSubscribers()

    private fun announced() = CompletableFuture.completedFuture(null)

    @Test
    fun `an event sent while the subscription is announced reaches the subscriber`() {
        // A peer that answers the announcement at once, before the announcement call has even returned.
        val reply = ConnectedMessage(gameId = 1, senderId = 2)
        val stream = subscribers.subscribe(gameId = 1, userId = 1) {
            subscribers.publish(reply)
            announced()
        }

        val events = stream.subscribe().withSubscriber(AssertSubscriber.create<EventMessage>(10))

        events.assertItems(reply)
    }

    @Test
    fun `events wait until the subscriber requests them`() {
        val stream = subscribers.subscribe(gameId = 1, userId = 1) { announced() }
        val events = stream.subscribe().withSubscriber(AssertSubscriber.create<EventMessage>(0))

        val first = ConnectedMessage(gameId = 1, senderId = 2)
        val second = ConnectedMessage(gameId = 1, senderId = 3)
        subscribers.publish(first)
        subscribers.publish(second)
        events.assertHasNotReceivedAnyItem()

        events.request(2)
        events.assertItems(first, second)
    }

    @Test
    fun `a subscriber gets the events addressed to it and those to everyone from others`() {
        val events = subscribers.subscribe(gameId = 1, userId = 1) { announced() }
            .subscribe().withSubscriber(AssertSubscriber.create<EventMessage>(10))

        val toEveryone = ConnectedMessage(gameId = 1, senderId = 2)
        val toUser = PeerClosingMessage(gameId = 1, senderId = 2, recipientId = 1)
        subscribers.publish(toEveryone)
        subscribers.publish(toUser)
        subscribers.publish(ConnectedMessage(gameId = 1, senderId = 1)) // its own
        subscribers.publish(PeerClosingMessage(gameId = 1, senderId = 2, recipientId = 3)) // someone else's
        subscribers.publish(ConnectedMessage(gameId = 2, senderId = 2)) // another game

        events.assertItems(toEveryone, toUser)
    }

    @Test
    fun `a failed announcement fails the stream`() {
        val failure = IllegalStateException("broker down")
        val events = subscribers.subscribe(gameId = 1, userId = 1) { CompletableFuture.failedFuture<Void>(failure) }
            .subscribe().withSubscriber(AssertSubscriber.create<EventMessage>(10))

        events.assertFailedWith(IllegalStateException::class.java, "broker down")
        assertThat(subscribers.size).isZero()
    }

    @Test
    fun `a cancelled stream is unregistered`() {
        val events = subscribers.subscribe(gameId = 1, userId = 1) { announced() }
            .subscribe().withSubscriber(AssertSubscriber.create<EventMessage>(10))
        assertThat(subscribers.size).isEqualTo(1)

        events.cancel()

        assertThat(subscribers.size).isZero()
    }

    @Test
    fun `a failed announcement ends the stream at once, even with events waiting`() {
        val announcement = CompletableFuture<Void>()
        val events = subscribers.subscribe(gameId = 1, userId = 1) { announcement }
            .subscribe().withSubscriber(AssertSubscriber.create<EventMessage>(0))
        subscribers.publish(ConnectedMessage(gameId = 1, senderId = 2)) // waits: nothing requested yet

        announcement.completeExceptionally(IllegalStateException("broker down"))

        events.assertFailedWith(IllegalStateException::class.java, "broker down")
        assertThat(subscribers.size).isZero()
    }

    @Test
    fun `a stream that falls too far behind fails and is unregistered`() {
        val events = subscribers.subscribe(gameId = 1, userId = 1) { announced() }
            .subscribe().withSubscriber(AssertSubscriber.create<EventMessage>(0))

        // The buffer holds BUFFER_SIZE events, and the merge in front of the subscriber one more.
        repeat(LocalEventSubscribers.BUFFER_SIZE + 2) { subscribers.publish(ConnectedMessage(gameId = 1, senderId = 2)) }

        events.assertFailedWith(io.smallrye.mutiny.subscription.BackPressureFailure::class.java)
        assertThat(subscribers.size).isZero()
    }
}
