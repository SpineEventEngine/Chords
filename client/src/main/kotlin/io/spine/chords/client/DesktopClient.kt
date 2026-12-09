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

package io.spine.chords.client

import com.google.protobuf.Message
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.Status.Code.CANCELLED
import io.grpc.Status.Code.UNAVAILABLE
import io.grpc.StatusRuntimeException
import io.spine.base.CommandMessage
import io.spine.base.EntityState
import io.spine.base.Error
import io.spine.base.EventMessage
import io.spine.base.EventMessageField
import io.spine.client.ActorRequestFactory
import io.spine.client.ClientRequest
import io.spine.client.CompositeEntityStateFilter
import io.spine.client.CompositeFilter
import io.spine.client.EventFilter.eq
import io.spine.client.OrderBy.Direction
import io.spine.client.OrderBy.Direction.ASCENDING
import io.spine.client.OrderBy.Direction.DESCENDING
import io.spine.client.QueryBuilder
import io.spine.client.Subscription
import io.spine.client.grpc.QueryServiceGrpc
import io.spine.core.UserId
import io.spine.query.EntityColumn
import java.lang.Runtime.getRuntime
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Allows active gRPC streams time to finish after the client channel is closed.
 */
private const val ChannelShutdownTimeoutSeconds = 5L

/**
 * Provides API to interact with the application server via gRPC.
 *
 * @param channel The owned channel used for server requests.
 * @param user The callback that should return the user ID on whose behalf
 *   the `DesktopClient` should send requests to the server.
 *   If the callback return `null` the client will send requests
 *   to the server on behalf of the guest user.
 * @param observationContext Runs observations, blocking reads, and subscription cleanup.
 *   Tests may supply a controlled dispatcher when their channel responds synchronously.
 */
@Suppress(
    "TooManyFunctions" /* The functions implement the public Client contract. */
)
public class DesktopClient internal constructor(
    private val channel: ManagedChannel,
    private val user: () -> UserId?,
    private val observationContext: CoroutineContext = IO
) : Client {

    /**
     * Releases calls left on an obsolete connection when the application reports a network change.
     */
    private val recoverableChannel = RecoverableChannel(channel)

    /**
     * Connects through a channel configured by the application. All requests, including those
     * after [reconnect], use that channel and its interceptors. [close] shuts it down.
     *
     * @param channel A channel dedicated to this client.
     * @param user Supplies the actor for each request, or `null` for a guest.
     */
    public constructor(
        channel: ManagedChannel,
        user: () -> UserId? = { null }
    ) : this(channel, user, IO)

    /**
     * Connects to the application server and owns the resulting channel.
     *
     * @param host The host of the application server.
     * @param port The port accepting gRPC connections.
     * @param user Supplies the actor for each request, or `null` for a guest.
     */
    public constructor(
        host: String,
        port: Int,
        user: () -> UserId? = { null }
    ) : this(
        ManagedChannelBuilder.forAddress(host, port)
            .usePlaintext()
            .build(),
        user
    )

    /**
     * The request client for the current connection, with its subscription registry.
     *
     * Spine retains failed subscriptions until a cancellation RPC succeeds. Replacing this
     * client on reconnect releases that registry even when the old server cannot be reached.
     */
    @Volatile
    private var spineClient: io.spine.client.Client =
        io.spine.client.Client.usingChannel(recoverableChannel)
            .build()

    /**
     * Reports whether the current request client retains subscription registrations.
     */
    internal val hasRegisteredSubscriptions: Boolean
        get() = !spineClient.subscriptions().isEmpty

    /**
     * Owns the lifecycle of the data observations created by this client:
     * their background scope, their reaction to connection changes, and their
     * shutdown.
     */
    private val observationScope =
        DataObservationScope({ connectionStatus.value }, observationContext)

    /**
     * Runs best-effort subscription cancellation requests.
     */
    private val cancellationScope = CoroutineScope(observationContext + SupervisorJob())

    /**
     * Prevents the client resources from being closed more than once.
     */
    private val closed = AtomicBoolean(false)

    /**
     * Observes channel state changes and reports connection status updates.
     */
    private val connectionMonitor = ConnectionMonitor(
        { requestConnection -> channel.getState(requestConnection) },
        { source, callback -> channel.notifyWhenStateChanged(source, callback) },
        observationScope::onConnectionStatusChanged
    )

    override val isOpen: Boolean get() = spineClient.isOpen
    override val connectionStatus: StateFlow<ConnectionStatus>
        get() = connectionMonitor.status
    override val userId: UserId? get() = user()

    init {
        observationScope.start()
        connectionMonitor.start()

        getRuntime().addShutdownHook(Thread {
            close()
        })
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        observationScope.close()
        connectionMonitor.close()
        cancellationScope.cancel()
        closeChannel()
    }

    /**
     * Restores the connection after system wake or a known network change,
     * without waiting for transport timeouts.
     *
     * Pending calls and subscription streams fail with a connection error. Observations and page
     * navigators recover automatically, retaining their latest data. Commands are never replayed;
     * an interrupted command may already have reached the server. Closed clients remain closed.
     */
    public fun reconnect() {
        if (closed.get()) return
        recoverableChannel.reconnect {
            spineClient = io.spine.client.Client.usingChannel(recoverableChannel)
                .build()
        }
    }

    override fun <E : EntityState<*>> readAndObserve(
        entityClass: Class<E>,
        extractId: (E) -> Any
    ): DataObservation<List<E>> = createObservation(
        initialValue = emptyList(),
        read = {
            runQuery(entityClass)
        },
        subscribe = { onUpdate, onRemoval, onError ->
            subscribeTo(
                entityClass = entityClass,
                onUpdate = onUpdate,
                onRemoval = onRemoval,
                onError = onError
            )
        },
        applyUpdate = { entities, entity ->
            updateList(entities, entity, extractId)
        },
        applyRemoval = { entities, id ->
            entities.filterNot { extractId(it) == id }
        }
    )

    override fun <E : EntityState<*>> readAndObserve(
        entityClass: Class<E>,
        extractId: (E) -> Any,
        queryFilter: CompositeFilter,
        observeFilter: CompositeEntityStateFilter
    ): DataObservation<List<E>> = createObservation(
        initialValue = emptyList(),
        read = {
            runQuery(entityClass) { where(queryFilter) }
        },
        subscribe = { onUpdate, onRemoval, onError ->
            subscribeTo(
                entityClass = entityClass,
                onUpdate = onUpdate,
                onRemoval = onRemoval,
                onError = onError,
                filter = observeFilter
            )
        },
        applyUpdate = { entities, entity ->
            updateList(entities, entity, extractId)
        },
        applyRemoval = { entities, id ->
            entities.filterNot { extractId(it) == id }
        }
    )

    /**
     * Server-side page selection through the Spine query service.
     * An empty [queryFilters] list selects all entities of the requested type.
     */
    @Suppress("SpreadOperator" /* Spine accepts composite query filters only through varargs. */)
    override fun <E : EntityState<*>> readPage(
        entityClass: Class<E>,
        queryFilters: List<CompositeFilter>,
        orderBy: EntityColumn<*, *>,
        direction: Direction,
        limit: Int
    ): List<E> {
        validatePage(direction, limit)
        return runQuery(entityClass) {
            if (queryFilters.isNotEmpty()) where(*queryFilters.toTypedArray())
            orderBy(orderBy.name().value, direction)
            limit(limit)
        }
    }

    /**
     * Rereads a bounded page after changes that may alter its membership or ordering.
     */
    override fun <E : EntityState<*>> readPageAndObserve(
        entityClass: Class<E>,
        queryFilters: List<CompositeFilter>,
        observeFilter: CompositeEntityStateFilter?,
        orderBy: EntityColumn<*, *>,
        direction: Direction,
        limit: Int
    ): DataObservation<List<E>> {
        validatePage(direction, limit)
        return createObservation<List<E>, E>(
            initialValue = emptyList(),
            read = {
                readPage(
                    entityClass = entityClass,
                    queryFilters = queryFilters,
                    orderBy = orderBy,
                    direction = direction,
                    limit = limit
                )
            },
            subscribe = { onUpdate, onRemoval, onError ->
                subscribeTo(
                    entityClass = entityClass,
                    onUpdate = onUpdate,
                    onRemoval = onRemoval,
                    onError = onError,
                    filter = observeFilter
                )
            }
        )
    }

    /**
     * Rejects invalid page arguments before any query or subscription reaches the server.
     */
    private fun validatePage(direction: Direction, limit: Int) {
        require(limit > 0) { "Page limit must be positive." }
        require(direction == ASCENDING || direction == DESCENDING) {
            "Page ordering direction must be ascending or descending."
        }
    }

    override fun <E : EntityState<*>> readOneAndObserve(
        entityClass: Class<E>,
        queryFilter: CompositeFilter,
        observeFilter: CompositeEntityStateFilter
    ): DataObservation<E?> = createObservation(
        initialValue = null,
        read = {
            runQuery(entityClass) { where(queryFilter) }
                .firstOrNull()
        },
        subscribe = { onUpdate, onRemoval, onError ->
            subscribeTo(
                entityClass = entityClass,
                onUpdate = onUpdate,
                onRemoval = onRemoval,
                onError = onError,
                filter = observeFilter
            )
        },
        applyUpdate = { _, entity -> entity }
    )

    override fun <E : EntityState<*>> readOneAndObserve(
        entityClass: Class<E>,
        queryFilter: CompositeFilter,
        observeFilter: CompositeEntityStateFilter,
        defaultValue: E
    ): DataObservation<E> = createObservation(
        initialValue = defaultValue,
        read = {
            runQuery(entityClass) { where(queryFilter) }
                .firstOrNull() ?: defaultValue
        },
        subscribe = { onUpdate, onRemoval, onError ->
            subscribeTo(
                entityClass = entityClass,
                onUpdate = onUpdate,
                onRemoval = onRemoval,
                onError = onError,
                filter = observeFilter
            )
        },
        applyUpdate = { _, entity -> entity }
    )

    override fun <E : EntityState<*>> readOneAndObserve(
        entityClass: Class<E>,
        id: Any
    ): DataObservation<E?> = createObservation(
        initialValue = null,
        read = {
            runQuery(entityClass) { byId(listOf(id)) }
                .firstOrNull()
        },
        subscribe = { onUpdate, onRemoval, onError ->
            subscribeTo(
                entityClass = entityClass,
                onUpdate = onUpdate,
                onRemoval = onRemoval,
                onError = onError,
                id = id
            )
        },
        applyUpdate = { _, entity -> entity }
    )

    override fun <E : EntityState<*>, M : Message> read(
        entityClass: Class<E>,
        id: M
    ): E? {
        val entities = runQuery(entityClass) { byId(id) }
        return entities.firstOrNull()
    }

    override fun <C : CommandMessage> postCommand(command: C) {
        var error: Throwable? = null
        try {
            clientRequest()
                .command(command)
                .onServerError { _, err: Error ->
                    error = ServerError(err)
                }
                .onStreamingError { err: Throwable ->
                    error = ServerCommunicationException(err)
                }
                .postAndForget()
        } catch (e: StatusRuntimeException) {
            val failure = if (e.status.code == UNAVAILABLE ||
                (e.status.code == CANCELLED && e.status.cause is ConnectionRestartedException)
            ) {
                ServerCommunicationException(e)
            } else {
                e
            }
            throw failure
        }
        error?.let { throw it }
    }

    override fun <C : CommandMessage> postCommand(
        command: C,
        consequences: CommandConsequences<C>
    ): EventSubscriptions = consequences.postAndProcessConsequences(command)

    override fun <E : EventMessage> onEvent(
        event: Class<E>,
        field: EventMessageField,
        fieldValue: Message,
        onNetworkError: ((Throwable) -> Unit)?,
        onEvent: (E) -> Unit
    ): EventSubscription {
        val requestClient = spineClient
        val eventSubscription = EventSubscriptionImpl { subscription ->
            cancelSubscription(subscription, requestClient)
        }
        try {
            val subscription = clientRequest(requestClient)
                .subscribeToEvent(event)
                .where(eq(field, fieldValue))
                .observe { evt ->
                    eventSubscription.onEvent()
                    onEvent(evt)
                }
                .onStreamingError({ err ->
                    if (eventSubscription.onStreamingFailure()) {
                        onNetworkError?.invoke(err)
                    }
                })
                .post()
            eventSubscription.install(subscription)
        } catch (e: StatusRuntimeException) {
            if (eventSubscription.onStreamingFailure()) {
                onNetworkError?.invoke(e)
            }
        }
        return eventSubscription
    }

    /**
     * Builds a dynamic query with the current actor and decodes Spine's validated response.
     * Uses the recoverable channel so reconnects have the same behavior as subscriptions.
     */
    private fun <E : EntityState<*>> runQuery(
        entityClass: Class<E>,
        configure: QueryBuilder.() -> Unit = {}
    ): List<E> {
        val query = ActorRequestFactory.newBuilder()
            .setActor(userId ?: io.spine.client.Client.DEFAULT_GUEST_ID)
            .build()
            .query()
            .select(entityClass)
            .apply(configure)
            .build()
        return QueryServiceGrpc.newBlockingStub(recoverableChannel)
            .read(query)
            .states(entityClass)
    }

    /**
     * A [ClientRequest] instance that can be used for building client's
     * requests to the server.
     */
    private fun clientRequest(requestClient: io.spine.client.Client = spineClient): ClientRequest {
        if (userId != null) {
            return requestClient.onBehalfOf(userId!!)
        }
        return requestClient.asGuest()
    }

    /**
     * Closes the channel without asking Spine Client to cancel all subscriptions.
     *
     * Spine Client retains subscriptions whose streams ended because the connection
     * failed. Its standard `close()` method would try to cancel these stale
     * subscriptions, which the server has already removed. Immediately shutting
     * down the channel terminates active streams without sending invalid
     * cancellation requests.
     */
    private fun closeChannel() {
        try {
            channel.shutdownNow()
                .awaitTermination(ChannelShutdownTimeoutSeconds, SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Creates and registers a recoverable data observation.
     *
     * The observation is returned as soon as it is registered, carrying
     * [initialValue]. Its initial read and subscription run in the observation
     * scope, so a slow or unresponsive server does not block the calling thread.
     *
     * When the connection is already known to be unavailable, no initial read
     * is attempted: the observation is returned waiting for a connection, and
     * the scope refreshes it once the connection is restored.
     *
     * Missing update or removal transformations reread the query using the active subscription.
     * Ordered pages preserve server-selected membership; single values resolve removals.
     */
    private fun <T, U> createObservation(
        initialValue: T,
        read: () -> T,
        subscribe: (
            onUpdate: (U) -> Unit,
            onRemoval: (Any) -> Unit,
            onError: (Throwable) -> Unit
        ) -> ObservationSubscription,
        applyUpdate: ((T, U) -> T)? = null,
        applyRemoval: ((T, Any) -> T)? = null
    ): DataObservation<T> {
        val observation = DataObservation(
            initialValue = initialValue,
            read = read,
            subscribe = { onChange, onInvalidated, onError ->
                subscribe(
                    { update ->
                        if (applyUpdate != null) {
                            onChange { value -> applyUpdate(value, update) }
                        } else {
                            onInvalidated()
                        }
                    },
                    { id ->
                        if (applyRemoval != null) {
                            onChange { value -> applyRemoval(value, id) }
                        } else {
                            onInvalidated()
                        }
                    },
                    onError
                )
            },
            connectionStatus = { connectionStatus.value },
            requestContext = observationContext,
            onCancelled = observationScope::unregister,
            onRecoveryNeeded = observationScope::retryWhileConnected,
            onRereadNeeded = { observation, generation ->
                observationScope.reread(observation, generation)
            }
        )
        observationScope.registerAndInitialize(observation)
        return observation
    }

    /**
     * Creates an entity subscription that forwards updates, removals, and failures.
     */
    private fun <E : EntityState<*>> subscribeTo(
        entityClass: Class<E>,
        onUpdate: (E) -> Unit,
        onRemoval: (Any) -> Unit,
        onError: (Throwable) -> Unit,
        filter: CompositeEntityStateFilter? = null,
        id: Any? = null
    ): ObservationSubscription {
        val requestClient = spineClient
        val request = clientRequest(requestClient)
            .subscribeTo(entityClass)
            .observe(onUpdate)
            .whenNoLongerMatching(Any::class.java, onRemoval)
            .onStreamingError(onError)
        filter?.let {
            request.where(it)
        }
        id?.let { request.byId(listOf(it)) }
        val subscription = request.post()
        return ObservationSubscription {
            cancelSubscription(subscription, requestClient)
        }
    }

    /**
     * Sends a best-effort cancellation request without blocking the caller.
     */
    private fun cancelSubscription(
        subscription: Subscription,
        requestClient: io.spine.client.Client
    ) {
        cancellationScope.launch {
            try {
                requestClient.subscriptions().cancel(subscription)
            } catch (_: Exception) {
                // The stream or channel may have failed before cancellation.
            }
        }
    }

    /**
     * Updates the content of [entities] by merging in the given [entity]
     * into it.
     *
     * The merging here is either an addition of the new item specified by
     * the [entity] parameter, or, if there's already an item that has the same
     * ID in the field identified by [extractId], a replacement of
     * the corresponding item with the one passed in [entity].
     *
     * @param entities A list to be updated.
     * @param entity An item that has to be merged into the list.
     * @param extractId A function that, given a list item, or a value of
     *   [entity], retrieves its ID.
     */
    private fun <E : EntityState<*>> updateList(
        entities: List<E>,
        entity: E,
        extractId: (E) -> Any
    ): List<E> {
        val existingItemIndex = entities.indexOfFirst { e ->
            extractId(e) == extractId(entity)
        }

        return if (existingItemIndex != -1) {
            entities.subList(0, existingItemIndex) +
                    entity +
                    entities.subList(existingItemIndex + 1, entities.size)
        } else {
            entities + entity
        }
    }
}

/**
 * An [EventSubscription] implementation.
 *
 * @param cancelSubscriptionRequest Sends an explicit subscription cancellation
 *   request to the server.
 */
internal open class EventSubscriptionImpl(
    cancelSubscriptionRequest: (Subscription) -> Unit
) : EventSubscription {

    /**
     * Releases the originating registry after this handle no longer needs to send cancellation.
     */
    private var cancellationRequest: ((Subscription) -> Unit)? = cancelSubscriptionRequest

    /**
     * Guards the mutable subscription state.
     */
    private val stateLock = Any()

    override val active: Boolean
        get() = synchronized(stateLock) {
            subscription != null
        }

    /**
     * A flag specifying whether the subscription has been cancelled or failed.
     *
     * It is the same as ![active] with one difference. Since the subscription
     * activation can take a notable period of time (especially with network
     * connectivity issues), it is possible that the subscription can be
     * canceled _before_ its activation completes. This property allows
     * distinguishing this scenario.
     *
     * It is only needed internally because [Client.onEvent] returns only after
     * the subscription has been activated or after its activation has failed.
     */
    internal val canceled: Boolean
        get() = synchronized(stateLock) {
            isCancelled
        }

    /**
     * Indicates whether this subscription handle has reached a terminal state.
     */
    private var isCancelled = false

    /**
     * Requests cancellation when an asynchronously created subscription is installed.
     */
    private var cancelWhenInstalled = false

    /**
     * A Spine [Subscription], which was made, or `null` if it either hasn't
     * been made yet, or cancelled already.
     */
    private var subscription: Subscription? = null

    /**
     * The currently scheduled subscription timeout, if any.
     */
    private var timeoutJob: Job? = null

    @OptIn(
        // Timeout coroutine is canceled manually on demand.
        DelicateCoroutinesApi::class
    )
    override fun withTimeout(
        timeout: Duration,
        onTimeout: suspend () -> Unit,
    ) {
        cancelTimeout()
        timeoutJob = GlobalScope.launch(IO) {
            delay(timeout)
            if (timeoutJob != null) {
                // Event subscription should be cancelled BEFORE calling the
                // timeout callback to prevent a condition when both an event
                // callback and its timeout callback have been invoked.
                cancelSubscription()

                onTimeout()

                // Timeout job should be canceled AFTER invoking a callback
                // to ensure that `onTimeout` callback's coroutine scope still
                // works normally.
                cancelTimeout()
            }
        }
    }

    /**
     * Invoked internally for the subscription to perform any operations, which
     * have to be performed whenever an expected event is emitted.
     */
    fun onEvent() {
        cancelTimeout()
    }

    /**
     * Installs a successfully created subscription unless this handle has
     * already received a failure or cancellation.
     */
    internal fun install(newSubscription: Subscription) {
        val shouldCancel = synchronized(stateLock) {
            if (!isCancelled) {
                subscription = newSubscription
                false
            } else {
                val pendingCancellation = cancelWhenInstalled
                cancelWhenInstalled = false
                pendingCancellation
            }
        }
        if (shouldCancel) {
            sendCancellationSafely(newSubscription)
        }
    }

    /**
     * Marks the subscription as inactive after its stream has failed.
     *
     * No cancellation request is sent because the server has already ended
     * and removed the failed subscription.
     *
     * @return `true` if this is the first terminal signal for the subscription.
     */
    internal fun onStreamingFailure(): Boolean {
        val failureAccepted = synchronized(stateLock) {
            if (isCancelled) {
                false
            } else {
                isCancelled = true
                cancelWhenInstalled = false
                subscription = null
                cancellationRequest = null
                true
            }
        }
        if (failureAccepted) {
            cancelTimeout()
        }
        return failureAccepted
    }

    override fun cancel() {
        cancelSubscription()
        cancelTimeout()
    }

    /**
     * Marks this handle as cancelled and cancels an installed subscription.
     */
    private fun cancelSubscription() {
        val previousSubscription = synchronized(stateLock) {
            if (isCancelled) {
                return@synchronized null
            }
            val current = subscription
            subscription = null
            isCancelled = true
            cancelWhenInstalled = current == null
            current
        }
        if (previousSubscription != null) {
            sendCancellationSafely(previousSubscription)
        }
    }

    /**
     * Sends a best-effort cancellation request for the given [subscription].
     */
    private fun sendCancellationSafely(subscription: Subscription) {
        val request = synchronized(stateLock) {
            cancellationRequest.also { cancellationRequest = null }
        }
        try {
            request?.invoke(subscription)
        } catch (_: Exception) {
            // The server may already have removed a failed subscription.
        }
    }

    /**
     * Cancels and clears the currently scheduled timeout.
     */
    private fun cancelTimeout() {
        if (timeoutJob != null) {
            timeoutJob?.cancel()
            timeoutJob = null
        }
    }
}
