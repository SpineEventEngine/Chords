/*
 * Copyright 2026, TeamDev. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Redistribution and use in source and/or binary forms, with or without
 * modification, must retain the above copyright notice and the following
 * disclaimer.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
 * "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
 * LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
 * A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
 * OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
 * SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
 * LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
 * THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package io.spine.chords.client.testing

import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.ConnectivityState
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import io.spine.base.EntityState
import io.spine.base.Identifier
import io.spine.chords.client.DesktopClient
import io.spine.client.EntityId
import io.spine.client.EntityStateUpdate
import io.spine.client.EntityStateWithVersion
import io.spine.client.EntityUpdates
import io.spine.client.Query
import io.spine.client.QueryResponse
import io.spine.client.Subscription
import io.spine.client.SubscriptionId
import io.spine.client.SubscriptionUpdate
import io.spine.client.Topic
import io.spine.core.Ack
import io.spine.core.Command
import io.spine.core.Responses
import io.spine.protobuf.AnyPacker
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.channels.Channel

/**
 * Supplies protocol responses to the real Spine client without network or transport threads.
 *
 * @param observationContext Schedules observations, including reads, on a controllable dispatcher.
 */
@Suppress("TooManyFunctions" /* Implements the gRPC channel and drives observation responses. */)
internal class ObservationChannel(
    observationContext: CoroutineContext = IO
) : ManagedChannel(), AutoCloseable {

    /**
     * Supplies the next complete query result.
     */
    var items: List<EntityState<*>> = emptyList()

    /**
     * Captures the query sent to the server so ordering and limits can be checked.
     */
    @Volatile
    var lastQuery: Query? = null
        private set

    /**
     * Captures the most recently requested subscription filter.
     */
    @Volatile
    var lastTopic: Topic? = null
        private set

    /**
     * Captures the most recently posted command.
     */
    @Volatile
    var lastCommand: Command? = null
        private set

    /**
     * Supplies the status that acknowledges each posted command.
     */
    var commandStatus: io.spine.core.Status = Responses.statusOk()

    /**
     * Delivers subscription changes during a read to exercise refresh ordering.
     */
    var onRead: () -> Unit = {}

    /**
     * Runs during transport reset before the pending calls are interrupted.
     */
    var onReconnect: () -> Unit = {}

    /**
     * Fails cancellation requests while simulating an unreachable server.
     */
    var cancellationFailure: Status? = null

    /**
     * Counts reads across the request thread and test thread.
     */
    private val reads = AtomicInteger()

    /**
     * Counts subscription RPCs independently of bounded query requests.
     */
    private val subscribes = AtomicInteger()

    /**
     * Counts activation streams opened by the client.
     */
    private val activations = AtomicInteger()

    /**
     * Counts cancellation RPCs sent by the client.
     */
    private val cancellations = AtomicInteger()

    /**
     * Retains completed cancellation responses even when a test starts waiting afterwards.
     */
    private val cancellationResponses = Channel<Unit>(Channel.UNLIMITED)

    /**
     * Counts responses consumed by this channel's single test driver.
     */
    private var awaitedCancellations = 0

    /**
     * Waits for the requested number of cancellation RPCs to finish responding.
     */
    suspend fun awaitCancellations(count: Int) {
        while (awaitedCancellations < count) {
            cancellationResponses.receive()
            awaitedCancellations++
        }
    }

    /**
     * The number of subscription requests observed by this channel.
     */
    val subscribeCount: Int get() = subscribes.get()

    /**
     * The number of activation streams opened through this channel.
     */
    val activationCount: Int get() = activations.get()

    /**
     * The number of explicit subscription cancellations sent through this channel.
     */
    val cancelCount: Int get() = cancellations.get()

    /**
     * Identifies when an asynchronous reread has begun.
     */
    val readCount: Int get() = reads.get()

    /**
     * Retains active streams until the client cancels them.
     */
    private val streams = ConcurrentHashMap<Subscription, (SubscriptionUpdate) -> Unit>()

    /**
     * Prevents requests after the owning client closes.
     */
    private var closed = false

    /**
     * Counts explicit connection replacements while the channel still reports itself ready.
     */
    var reconnectCount: Int = 0
        private set

    /**
     * Exercises the public observation methods with the production subscription adapter.
     */
    val client = DesktopClient(
        channel = this,
        user = { null },
        observationContext = observationContext
    )

    /**
     * Creates a call that delivers the response selected by its gRPC method.
     */
    override fun <ReqT, RespT> newCall(
        method: MethodDescriptor<ReqT, RespT>,
        callOptions: CallOptions
    ): ClientCall<ReqT, RespT> = object : ClientCall<ReqT, RespT>() {

        /**
         * Receives the response through Spine's normal gRPC callbacks.
         */
        private var responseListener: Listener<RespT>? = null

        /**
         * Holds the request until the client finishes sending it.
         */
        private var request: ReqT? = null

        /**
         * Prevents a completed unary call from receiving a second terminal response.
         */
        private var finished = false

        /**
         * Installs the listener before any response is delivered.
         */
        override fun start(listener: Listener<RespT>, headers: Metadata) {
            responseListener = listener
        }

        /**
         * Stores the unary request for completion.
         */
        override fun sendMessage(message: ReqT) {
            request = message
        }

        /**
         * Accepts demand; these tests deliver bounded responses synchronously.
         */
        override fun request(numMessages: Int): Unit = Unit

        /**
         * Releases a pending RPC while captured update callbacks remain usable for late delivery.
         */
        override fun cancel(message: String?, cause: Throwable?) {
            if (!finished) {
                finished = true
                (request as? Subscription)?.let { streams.remove(it) }
                val status = Status.CANCELLED
                    .withDescription(message)
                    .withCause(cause)
                responseListener?.onClose(status, Metadata())
            }
        }

        /**
         * Delivers the unary result or retains an active subscription stream.
         */
        override fun halfClose() {
            check(!closed)
            val listener = checkNotNull(responseListener)
            val failure = cancellationFailure
            if (method.bareMethodName == "Cancel" && failure != null) {
                cancellations.incrementAndGet()
                finished = true
                listener.onClose(failure, Metadata())
                return
            }
            respond(method = method.bareMethodName, request = checkNotNull(request)) { response ->
                // Each method below supplies the response type declared by its gRPC descriptor.
                @Suppress("UNCHECKED_CAST")
                listener.onMessage(response as RespT)
            }
            if (method.bareMethodName != "Activate") {
                finished = true
                listener.onClose(Status.OK, Metadata())
            }
        }
    }

    /**
     * Implements only the command, read, and subscription methods exercised by client tests.
     */
    private fun respond(method: String?, request: Any, reply: (Any) -> Unit) {
        when (method) {
            "Post" -> {
                val command = request as Command
                lastCommand = command
                reply(Ack.newBuilder()
                    .setMessageId(AnyPacker.pack(command.id))
                    .setStatus(commandStatus)
                    .build())
            }
            "Read" -> {
                lastQuery = request as Query
                reads.incrementAndGet()
                val result = items.map {
                    EntityStateWithVersion.newBuilder()
                        .setState(AnyPacker.pack(it))
                        .build()
                }
                onRead()
                reply(QueryResponse.newBuilder()
                    .setResponse(Responses.ok())
                    .addAllMessage(result)
                    .build())
            }
            "Subscribe" -> {
                subscribes.incrementAndGet()
                lastTopic = request as Topic
                reply(Subscription.newBuilder()
                    .setId(SubscriptionId.newBuilder()
                        .setValue(Identifier.newUuid()))
                    .setTopic(request)
                    .build())
            }
            "Activate" -> {
                activations.incrementAndGet()
                streams[request as Subscription] = reply
            }
            "Cancel" -> {
                cancellations.incrementAndGet()
                streams.remove(request as Subscription)
                reply(Responses.ok())
                cancellationResponses.trySend(Unit)
            }
            else -> error("Unexpected gRPC method: $method")
        }
    }

    /**
     * Reports an entity as archived, deleted, or outside the subscription filter.
     */
    fun remove(id: Any) {
        emit(removalUpdate(id))
    }

    /**
     * Captures current streams for late delivery and reports how many callbacks receive it.
     */
    fun captureRemoval(id: Any): () -> Int {
        val recipients = streams.toMap()
        val update = removalUpdate(id)
        return { emit(update, recipients) }
    }

    /**
     * Wraps an entity ID in Spine's removal notification format.
     */
    private fun removalUpdate(id: Any): EntityStateUpdate {
        val entityId = EntityId.newBuilder()
            .setId(Identifier.pack(id))
            .build()
        return EntityStateUpdate.newBuilder()
            .setId(AnyPacker.pack(entityId))
            .setNoLongerMatching(true)
            .build()
    }

    /**
     * Reports a matching entity state, including reappearance after a removal.
     */
    fun update(entity: EntityState<*>) {
        val id = entity.getField(entity.descriptorForType.fields.first())
        emit(EntityStateUpdate.newBuilder()
            .setId(Identifier.pack(id))
            .setState(AnyPacker.pack(entity))
            .build())
    }

    /**
     * Sends a wire-format update to the selected streams and counts delivered callbacks.
     */
    private fun emit(
        update: EntityStateUpdate,
        recipients: Map<Subscription, (SubscriptionUpdate) -> Unit> = streams.toMap()
    ): Int {
        var delivered = 0
        recipients.forEach { (subscription, reply) ->
            reply(SubscriptionUpdate.newBuilder()
                .setSubscription(subscription)
                .setResponse(Responses.ok())
                .setEntityUpdates(EntityUpdates.newBuilder()
                    .addUpdate(update))
                .build())
            delivered++
        }
        return delivered
    }

    /**
     * Identifies the test channel without resolving a network host.
     */
    override fun authority(): String = "observation-test"

    /**
     * Keeps the channel connected until the owning client closes.
     */
    override fun getState(requestConnection: Boolean): ConnectivityState =
        if (closed) ConnectivityState.SHUTDOWN else ConnectivityState.READY

    /**
     * Keeps connection changes outside these subscription tests.
     */
    override fun notifyWhenStateChanged(source: ConnectivityState, callback: Runnable): Unit = Unit

    /**
     * Records recovery without manufacturing a connection-status transition.
     */
    override fun enterIdle() {
        reconnectCount++
        onReconnect()
    }

    /**
     * Reports whether the owning client has closed the channel.
     */
    override fun isShutdown(): Boolean = closed

    /**
     * Reports immediate termination because no transport threads are started.
     */
    override fun isTerminated(): Boolean = closed

    /**
     * Returns immediately because this channel has no asynchronous shutdown.
     */
    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = closed

    /**
     * Releases retained subscription callbacks.
     */
    override fun shutdown(): ManagedChannel {
        closed = true
        streams.clear()
        return this
    }

    /**
     * Closes the controlled channel without a transport grace period.
     */
    override fun shutdownNow(): ManagedChannel = shutdown()

    /**
     * Closes the client and its observation scope after each test.
     */
    override fun close() {
        client.close()
    }
}
