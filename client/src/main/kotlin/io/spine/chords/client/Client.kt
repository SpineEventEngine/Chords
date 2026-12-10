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
import io.spine.base.CommandMessage
import io.spine.base.EntityState
import io.spine.base.EventMessage
import io.spine.base.EventMessageField
import io.spine.client.CompositeEntityStateFilter
import io.spine.client.CompositeFilter
import io.spine.client.OrderBy.Direction
import io.spine.core.ErrorCase
import io.spine.core.UserId
import io.spine.query.EntityColumn
import kotlin.time.Duration
import kotlinx.coroutines.flow.StateFlow

/**
 * Provides an API for interacting with the application server.
 */
@Suppress("TooManyFunctions" /* Groups the supported server communication operations. */)
public interface Client {

    /**
     * Signifies whether the connection with the server is open.
     *
     * @see close
     */
    public val isOpen: Boolean

    /**
     * The current status of the connection with the server.
     *
     * This status is independent from [isOpen]. An open client can temporarily
     * have an unavailable connection and reconnect later.
     */
    public val connectionStatus: StateFlow<ConnectionStatus>

    /**
     * The ID of the user on whose behalf this `Client` should send requests to
     * the server.
     */
    public val userId: UserId?

    /**
     * Reads the list of entities with the [entityClass] class and returns an
     * observation that maintains an up-to-date list.
     * Archived and deleted entities are removed when the server reports them.
     *
     * This function returns without waiting for the server. The observation is
     * returned with an empty list, and the list read from the server appears in
     * it once the initial read and subscription complete. Until then its status
     * is [DataObservationStatus.Refreshing], or
     * [DataObservationStatus.WaitingForConnection] when the connection is
     * already known to be unavailable.
     *
     * If the connection with the server is lost, the returned observation
     * retains the last received list. It automatically re-reads the complete
     * list and creates a new subscription when the connection is restored.
     * Call [DataObservation.cancel] when the observation is no longer needed.
     *
     * @param E A type of entities being read and observed.
     *
     * @param entityClass A class of entities that should be read and observed.
     * @param extractId A callback that should read the value of
     *   the entity's ID.
     * @return An observation that contains the current list and its
     *   observation status.
     */
    public fun <E : EntityState<*>> readAndObserve(
        entityClass: Class<E>,
        extractId: (E) -> Any
    ): DataObservation<List<E>>

    /**
     * Reads all entities of type [entityClass] that match the given
     * [queryFilter]. Then sets up observation to receive future updates to the
     * entities, filtering the observed updates using the provided
     * [observeFilter]. Entities are removed when they are archived, deleted,
     * or stop matching [observeFilter]. A later matching update adds them again.
     *
     * This function returns without waiting for the server. The observation is
     * returned with an empty list, and the list read from the server appears in
     * it once the initial read and subscription complete. Until then its status
     * is [DataObservationStatus.Refreshing], or
     * [DataObservationStatus.WaitingForConnection] when the connection is
     * already known to be unavailable.
     *
     * If the connection with the server is lost, the returned observation
     * retains the last received list. It automatically re-reads the complete
     * list and creates a new subscription when the connection is restored.
     * Call [DataObservation.cancel] when the observation is no longer needed.
     *
     * @param E A type of entities being read and observed.
     *
     * @param entityClass A class of entities that should be read and observed.
     * @param extractId A callback that should read the value of the entity's ID.
     * @param queryFilter A filter to apply when querying the initial list
     *   of entities.
     * @param observeFilter A filter to apply when observing updates to
     *   the entities, whose criteria should match the ones in [queryFilter].
     * @return An observation that contains the current list and its
     *   observation status.
     */
    public fun <E : EntityState<*>> readAndObserve(
        entityClass: Class<E>,
        extractId: (E) -> Any,
        queryFilter: CompositeFilter,
        observeFilter: CompositeEntityStateFilter
    ): DataObservation<List<E>>

    /**
     * Page data for a selection expressed by one composite filter.
     * Ordering, limits, and failures follow the overload accepting a list of composite filters.
     */
    public fun <E : EntityState<*>> readPage(
        entityClass: Class<E>,
        queryFilter: CompositeFilter,
        orderBy: EntityColumn<*, *>,
        direction: Direction,
        limit: Int
    ): List<E> =
        readPage(
            entityClass = entityClass,
            queryFilters = listOf(queryFilter),
            orderBy = orderBy,
            direction = direction,
            limit = limit
        )

    /**
     * Bounded, ordered entity data for callers that manage page selection directly.
     * Filters, ordering, and the positive [limit] apply on the server.
     *
     * Include an exclusive cursor condition in [queryFilters] for an adjacent page. [orderBy]
     * must define a unique, stable ordering when used for cursor pagination. This is a blocking
     * read, like [read]; call it off the UI thread. It creates no subscription.
     *
     * @param E The type of entity returned by the query.
     * @param entityClass The entity type to select on the server.
     * @param queryFilters Filters combined with AND; an empty list selects every entity.
     *   Each composite may contain AND or OR conditions. Append a cursor condition as a separate
     *   composite to preserve the selection's conditions.
     * @param orderBy The column that determines the result order.
     * @param direction Either [Direction.ASCENDING] or [Direction.DESCENDING].
     * @param limit The positive maximum number of entities to return.
     * @return The server-selected page, which may contain fewer than [limit] entities.
     * @throws IllegalArgumentException If [limit] or [direction] is invalid, before any request.
     */
    public fun <E : EntityState<*>> readPage(
        entityClass: Class<E>,
        queryFilters: List<CompositeFilter>,
        orderBy: EntityColumn<*, *>,
        direction: Direction,
        limit: Int
    ): List<E>

    /**
     * Live page data for a selection expressed by one composite query filter.
     * Loading, observation filtering, and recovery follow the
     * `queryFilters: List<CompositeFilter>` overload.
     */
    public fun <E : EntityState<*>> readPageAndObserve(
        entityClass: Class<E>,
        queryFilter: CompositeFilter,
        observeFilter: CompositeEntityStateFilter,
        orderBy: EntityColumn<*, *>,
        direction: Direction,
        limit: Int
    ): DataObservation<List<E>> =
        readPageAndObserve(
            entityClass = entityClass,
            queryFilters = listOf(queryFilter),
            observeFilter = observeFilter,
            orderBy = orderBy,
            direction = direction,
            limit = limit
        )

    /**
     * A live, bounded page for views that must reflect changes to an ordered selection.
     * Its lifecycle and connection recovery follow [readAndObserve].
     *
     * The server applies [queryFilters], [orderBy], [direction], and the positive [limit]. Matching
     * updates and removals cause a fresh page read so its membership and order remain correct;
     * the client never accumulates entities beyond the page.
     *
     * For cursor pagination, include a cursor condition in [queryFilters] and use a unique, stable
     * [orderBy] column. Cancel the previous observation when moving to another page. As with other
     * observations, this returns an initial empty list and reads asynchronously.
     *
     * Ordinary changes retain the subscription and [DataObservationStatus.Active] status while
     * rereading. Each completed page is published even if notifications received during that read
     * require a further read. Explicit refreshes can proceed between these reads.
     * A failed read retains the last value and follows [DataObservation]'s failure policy:
     * connection failures recover automatically; other failures require an explicit refresh.
     *
     * @param E The type of entity read and observed.
     * @param entityClass The entity type to select and observe on the server.
     * @param queryFilters Filters combined with AND; an empty list selects every entity.
     *   Each composite may contain AND or OR conditions. Append a cursor condition as a separate
     *   composite to preserve the selection's conditions.
     * @param observeFilter When present, must cover every change that can affect the page's
     *   membership or order, including entries that can move into the page. Defaults to `null`,
     *   which observes all changes to this entity type.
     * @param orderBy The column that determines the page's result order.
     * @param direction Either [Direction.ASCENDING] or [Direction.DESCENDING].
     * @param limit The positive maximum number of entities retained in the page.
     * @return An observation containing the current page and its lifecycle status.
     * @throws IllegalArgumentException If [limit] or [direction] is invalid, before any request.
     */
    public fun <E : EntityState<*>> readPageAndObserve(
        entityClass: Class<E>,
        queryFilters: List<CompositeFilter>,
        observeFilter: CompositeEntityStateFilter? = null,
        orderBy: EntityColumn<*, *>,
        direction: Direction,
        limit: Int
    ): DataObservation<List<E>>

    /**
     * Returns an observation that maintains an up-to-date nullable entity value
     * according to the given filter parameters.
     *
     * Note the following specifics of how special cases are handled:
     * - If more than one entity matches the criteria specified by [queryFilter]
     *   or [observeFilter], the returned observation gets the first matching
     *   value.
     * - If no entries match the specified criteria, the value is `null`.
     * - An archive, deletion, or removal from [observeFilter] triggers an asynchronous
     *   reread. The value becomes the first remaining match, or `null` if none remain.
     *   The subscription stays active during this read; failures follow [DataObservation]'s policy.
     *
     * This function returns without waiting for the server. The observation is
     * returned with a `null` value, and the value read from the server appears
     * in it once the initial read and subscription complete. Until then its
     * status is [DataObservationStatus.Refreshing], or
     * [DataObservationStatus.WaitingForConnection] when the connection is
     * already known to be unavailable.
     *
     * If the connection with the server is lost, the returned observation
     * retains the last received value. It automatically re-reads the value and
     * creates a new subscription when the connection is restored.
     * Call [DataObservation.cancel] when the observation is no longer needed.
     *
     * @param E A type of entity being read and observed.
     *
     * @param entityClass A class of entity value that should be
     *   read and observed.
     * @param queryFilter A filter to use for querying the initial entity value.
     * @param observeFilter A filter to use for observing entity updates, whose
     *   criteria should match the ones in [queryFilter].
     * @return An observation that contains an up-to-date entity value according
     *   to the given criteria, or `null` if no matching entity exists.
     */
    public fun <E : EntityState<*>> readOneAndObserve(
        entityClass: Class<E>,
        queryFilter: CompositeFilter,
        observeFilter: CompositeEntityStateFilter
    ): DataObservation<E?>

    /**
     * Returns an observation that maintains an up-to-date entity value
     * according to the given filter parameters.
     *
     * This overload guarantees a non-null value by using [defaultValue] when no
     * entity matches. If several entities match, the first one is used.
     * An archive, deletion, or removal from [observeFilter] triggers an asynchronous
     * reread. The value becomes the first remaining match, or [defaultValue] if none remain.
     * The subscription stays active during this read; failures follow [DataObservation]'s policy.
     *
     * This function returns without waiting for the server. The observation is
     * returned with [defaultValue], and the value read from the server appears
     * in it once the initial read and subscription complete. Until then its
     * status is [DataObservationStatus.Refreshing], or
     * [DataObservationStatus.WaitingForConnection] when the connection is
     * already known to be unavailable.
     *
     * If the connection with the server is lost, the returned observation
     * retains the last received value. It automatically re-reads the value and
     * creates a new subscription when the connection is restored.
     * Call [DataObservation.cancel] when the observation is no longer needed.
     *
     * @param E A type of entity being read and observed.
     *
     * @param entityClass A class of entity value that should be
     *   read and observed.
     * @param queryFilter A filter to use for querying the initial entity value.
     * @param observeFilter A filter to use for observing entity updates, whose
     *   criteria should match the ones in [queryFilter].
     * @param defaultValue A value to use when no matching records were found.
     * @return An observation that always contains either a matching entity or
     *   [defaultValue].
     */
    public fun <E : EntityState<*>> readOneAndObserve(
        entityClass: Class<E>,
        queryFilter: CompositeFilter,
        observeFilter: CompositeEntityStateFilter,
        defaultValue: E
    ): DataObservation<E>

    /**
     * Keeps one entity current by its identifier, without reading other entities.
     *
     * Returns without waiting for the server. The observation initially holds `null`, with
     * [DataObservationStatus.Refreshing] status, or [DataObservationStatus.WaitingForConnection]
     * when the connection is already known to be unavailable. The entity value appears once
     * the initial read and subscription complete.
     *
     * Later updates can make an absent, archived, or deleted entity available again.
     * Connection recovery and failures follow [DataObservation]'s policy;
     * call [DataObservation.cancel] when finished.
     *
     * @param E The entity state type.
     * @param entityClass The entity type to read and observe.
     * @param id The entity's `String`, `Int`, `Long`, or Protobuf message identifier.
     * @return An observation of the entity, with a `null` value while it is absent,
     *   archived, or deleted.
     */
    public fun <E : EntityState<*>> readOneAndObserve(
        entityClass: Class<E>,
        id: Any
    ): DataObservation<E?>

    /**
     * Retrieves an entity of the specified class with the given ID.
     *
     * @param entityClass The class of the entity to retrieve.
     * @param id The ID of the entity to retrieve.
     */
    public fun <E : EntityState<*>, M : Message> read(
        entityClass: Class<E>,
        id: M
    ): E?

    /**
     * Posts a command to the server.
     *
     * @param command A command that has to be posted.
     * @throws ServerError If the command couldn't be acknowledged due to an
     *   error on the server.
     * @throws ServerCommunicationException In case of a network communication
     *   failure that has occurred during posting of the command. It is unknown
     *   whether the command has been acknowledged in this case.
     */
    public fun <C: CommandMessage> postCommand(command: C)

    /**
     * Posts the given [command], and runs handlers for any of the consequences
     * specified with [consequences].
     *
     * The command is posted asynchronously and all registered command
     * consequence handlers are invoked asynchronously as well.
     *
     * Here's a simple usage example, which just includes a subscription to an
     * event expected to be emitted as a consequence of posting
     * the given command:
     * ```
     *     val command: ImportItem = createCommand()
     *     val eventSubscriptions = app.client.postCommand(command, consequences {
     *
     *         // Subscribe to an event that is expected to be emitted as
     *         // a consequence of this specific command.
     *         onEvent(
     *             ItemImported::class.java,
     *             ItemImported.Field.itemId(),
     *             command.itemId
     *         ) {
     *             showMessage("Item imported")
     *         }
     *     })
     * ```
     * Note that the `ItemImported` event with the given `itemId` field value is
     * expected indefinitely in this example, and it's also possible to specify
     * an event waiting timeout period as shown in the example below. If the
     * event of the specified type and specified field value is emitted several
     * times, then the respective handler will be invoked several times as well,
     * until the respective subscription is
     * [cancelled][EventSubscription.cancel]. All subscriptions made by the
     * given `CommandConsequences` instance can be cancelled by invoking the
     * [cancelAll][EventSubscriptions.cancelAll] method on the
     * [EventSubscriptions] instance returned by the `postCommand` function.
     *
     * Similarly, you can subscribe to any number of events, including
     * rejection events according to any respective consequences expected.
     *
     * Here's a more complex example, which also demonstrates tracking the
     * command's posting progress as well as handling various errors and
     * timeout conditions:
     * ```
     * val command: ImportItem = createCommand()
     * val inProgress: Boolean by remember { mutableStateOf(false) }
     *
     * app.client.postCommand(command, consequences {
     *     onBeforePost {
     *         inProgress = true
     *     }
     *     onServerError {
     *         showMessage("Unexpected server error has occurred.")
     *         inProgress = false
     *     }
     *     onEvent(
     *         ItemImported::class.java,
     *         ItemImported.Field.itemId(),
     *         command.itemId
     *     ) {
     *         showMessage("Item imported")
     *         inProgress = false
     *     }.withTimeout(30.seconds) {
     *         showMessage("The operation takes unexpectedly long to process. " +
     *                 "Please check the status of its execution later.")
     *         inProgress = false
     *     }
     *     onEvent(
     *         ItemAlreadyExists::class.java,
     *         ItemAlreadyExists.Field.itemId(),
     *         command.itemId
     *     ) {
     *         showMessage("Item already exists: ${command.itemName.value}")
     *         inProgress = false
     *     }
     *     onNetworkError {
     *         showMessage("Server connection failed.")
     *         inProgress = false
     *     }
     * })
     * ```
     *
     * See the [CommandConsequencesScope] documentation for the description of
     * declarations supported when creating a [CommandConsequences] instance.
     *
     * @param command The command that should be posted.
     * @param consequences A configuration of possible consequences and their
     *   respective handlers.
     * @return An object, which allows managing (e.g. cancelling) all event
     *   subscriptions made by this method according to the
     *   [consequences] parameter.
     * @see CommandConsequencesScope
     */
    public fun <C : CommandMessage> postCommand(
        command: C,
        consequences: CommandConsequences<C>
    ): EventSubscriptions

    /**
     * Subscribes to events with a given class and a given field value (which
     * would typically be the event's unique identifier field).
     *
     * The subscription remains active by waiting for events that satisfy the
     * specified criteria until the [cancel][EventSubscription.cancel] method
     * is invoked in the returned [EventSubscription] instance.
     *
     * @param event A class of events that have to be subscribed to.
     * @param field A field that should be used for identifying the events to be
     *   subscribed to.
     * @param fieldValue A value of the field that identifies the events to be
     *   subscribed to.
     * @param onNetworkError A callback triggered if network communication error
     *   occurs during subscribing or waiting for events. This callback can
     *   either be invoked synchronously communication fails while subscribing
     *   to events, or asynchronously, if the communication error happens after
     *   the subscription has been made. In either of these cases, the returned
     *   `EventSubscription` is transitioned into an inactive state and stops
     *   receiving events.
     * @param onEvent A callback, which will be invoked when the specified event
     *   is emitted.
     * @return An [EventSubscription] object, which represents the subscription
     *   that was made.
     */
    public fun <E : EventMessage> onEvent(
        event: Class<E>,
        field: EventMessageField,
        fieldValue: Message,
        onNetworkError: ((Throwable) -> Unit)? = null,
        onEvent: (E) -> Unit
    ): EventSubscription

    /**
     * Closes the client and shuts down the connection with the server.
     *
     * This will also cancel any subscriptions made with this client if they
     * haven't been closed explicitly. Once the client is closed, it cannot be
     * used anymore.
     *
     * @see isOpen
     */
    public fun close()
}

/**
 * The current connection status of a [Client].
 */
public enum class ConnectionStatus {

    /**
     * The connection is not currently used.
     */
    IDLE,

    /**
     * The client is establishing a connection.
     */
    CONNECTING,

    /**
     * The connection is ready to carry requests.
     */
    CONNECTED,

    /**
     * The connection is temporarily unavailable.
     */
    UNAVAILABLE,

    /**
     * The client is permanently closed and will not try to reconnect.
     *
     * This status lets applications distinguish a deliberate client shutdown
     * from a temporary connection failure and stop showing reconnection UI.
     */
    CLOSED
}

/**
 * The status of a [DataObservation].
 */
public sealed class DataObservationStatus {

    /**
     * The observation is receiving updates.
     */
    public object Active : DataObservationStatus()

    /**
     * The observation is retaining its last value until the connection is
     * restored.
     */
    public object WaitingForConnection : DataObservationStatus()

    /**
     * The observation is re-reading its data and creating a new subscription.
     */
    public object Refreshing : DataObservationStatus()

    /**
     * The observation could not read data or create a subscription.
     *
     * This status is terminal for automatic connection recovery because the
     * failure was not classified as a temporary connection loss. After
     * resolving the cause, call [DataObservation.refresh] explicitly to retry.
     *
     * @property error The failure that has occurred.
     */
    public data class Failed(
        public val error: Throwable
    ) : DataObservationStatus()

    /**
     * The observation has been cancelled permanently.
     */
    public object Cancelled : DataObservationStatus()
}

/**
 * A subscription for an event.
 */
public interface EventSubscription {

    /**
     * Returns `true`, if the subscription is active (waiting for events).
     */
    public val active: Boolean

    /**
     * Starts the countdown period [timeout] of waiting for the next event, and
     * invokes the provided [onTimeout] handler if the event is not emitted
     * during this period of time.
     *
     * If an event that matches the subscription criteria is not emitted in
     * the [timeout] period since this method is invoked, the [onTimeout]
     * callback is invoked, and the subscription is cancelled.
     *
     * Invoking [withTimeout] repeatedly before the [timeout] of the previous
     * `withTimeout` call has expired cancels the previous timeout period and
     * starts the countdown period specified with the [timeout] parameter anew.
     *
     * @param timeout A maximum period of time that the subscribed event should
     *   be waited for.
     * @param onTimeout A callback, which will be invoked if event is not
     *   emitted within the [timeout] period after this method is called.
     */
    public fun withTimeout(
        timeout: Duration,
        onTimeout: suspend () -> Unit
    )

    /**
     * Cancels the subscription.
     *
     * After a subscription is canceled, it stops receiving notifications about
     * emitted events.
     */
    public fun cancel()
}

/**
 * Represents a set of related subscriptions, e.g. the ones made as a result of
 * [Client.postCommand] method.
 */
public interface EventSubscriptions {

    /**
     * Cancels all subscriptions represented by this object.
     */
    public fun cancelAll()
}

/**
 * Signifies a failure that has occurred while communicating with the server.
 */
public class ServerCommunicationException(cause: Throwable) : RuntimeException(cause) {
    public companion object {
        /**
         * Identifies the serialized form of this exception.
         */
        private const val serialVersionUID: Long = -5438430153458733051L
    }
}

/**
 * Signifies that the server refused a request (e.g. an invalid command).
 *
 * @property errorCase The kind of problem the server reported.
 */
public class ServerError(
    public val errorCase: ErrorCase
) : RuntimeException("The server refused the request: `$errorCase`.") {
    public companion object {
        /**
         * Identifies the serialized form of this exception.
         */
        private const val serialVersionUID: Long = 4305506496524891171L
    }
}
