# Spine Chords Client

This library extends the set of components and facilities provided by the 
Chords Core and Chords Proto libraries with components that support server
connectivity using the [Spine Event Engine](https://spine.io/) framework.

## Using Spine Chords Client in a Gradle project

Add a dependency to the library as follows:
```kotlin
dependencies {
    implementation("io.spine.chords:spine-chords-client:$chordsVersion")
}
```
Besides, make sure to add all dependencies for 
the [Spine Chords Proto](../core/README.md) library.

## Overview of library's facilities

### Extending Application Shell with server communication capabilities

One of the central pieces that this library adds is the 
[Client](src/main/kotlin/io/spine/chords/client/Client.kt) interface, which
provides ways of interacting with the application server, as well as the
respective [DesktopClient](src/main/kotlin/io/spine/chords/client/DesktopClient.kt)
implementation.

Pass a configured `ManagedChannel` to `DesktopClient(channel)` to use custom transport
settings or interceptors. The client uses that channel after reconnecting and shuts it down
when closed. Use a separate channel for each client.

Since server communication can pervasively be needed throughout the
application's implementation, this library also introduces a respective
subclass of [Application](../core/src/main/kotlin/io/spine/chords/core/appshell/Application.kt),
called [ClientApplication](src/main/kotlin/io/spine/chords/client/appshell/ClientApplication.kt),
which includes a server connection. This way, a `Client` API is made accessible
via the [app.client](src/main/kotlin/io/spine/chords/client/appshell/ClientApplication.kt)
property, which is available globally.

### Observing server data and connection status

The `readAndObserve()` and `readOneAndObserve()` functions return a
[`DataObservation`](src/main/kotlin/io/spine/chords/client/DataObservation.kt).
A data observation supports direct value reads and property delegation outside a view.
In Compose, collect its value and status together so updates received during the first
composition also reach the UI:

```kotlin
@Composable
fun ProjectList(observation: DataObservation<List<Project>>) {
    val result = observation.collectAsState().value
    result.value.forEach { Text(it.name) }
}
```

These functions do not wait for the server. They return an observation that
already holds its initial or default value — an empty list, `null`, or the
supplied default — while the initial read and subscription proceed in the
background. The value read from the server appears in the observation once they
complete. `collectAsState()` delivers changes in the composition's coroutine context.
Leaving the view stops collection; the caller still manages the observation's lifetime. Creating an
observation therefore never blocks the UI thread, even when the server is
unreachable.

Observations remove entities when the server reports that they were archived,
deleted, or no longer match the subscription filter. A single-entity observation
asynchronously rereads its query after a removal and uses the first remaining
match, or `null` or its supplied default when none remain. A later matching
update makes the entity available again.

To observe one entity by ID without reading others, use
`readOneAndObserve(Project::class.java, projectId)`. Both the initial read and
the subscription are filtered by that ID. Custom `Client` implementations must
implement this overload when upgrading to `2.0.0-SNAPSHOT.135`.

A new observation carries the `DataObservationStatus.Refreshing` status while
its initial read is in progress. If the connection is already known to be
unavailable, the observation is instead returned in
`DataObservationStatus.WaitingForConnection` and is refreshed once the
connection is restored, without a request being spent on a channel that is
known to be down.

If the server connection is lost, an observation retains its last value. After
the connection is restored, it automatically re-reads its complete value and
creates a new subscription. Consumers can inspect `DataObservation.status`
when they need to distinguish active, waiting, refreshing, failed, and
cancelled observations.

The caller owns each observation's lifecycle. Call `DataObservation.cancel()`
when an observation is no longer needed so its server subscription and
automatic recovery registration can be released.

Failures that are not classified as temporary connection loss produce a
`DataObservationStatus.Failed` status. They are not retried during later
connection cycles. After resolving the cause, call `DataObservation.refresh()`
explicitly to retry the observation.

Applications can collect `Client.connectionStatus` to show connection-wide UI:

```kotlin
val connectionStatus by app.client.connectionStatus.collectAsState()
```

The status distinguishes connecting, connected, temporarily unavailable, and
closed clients. It lets applications notify users while ordinary data
observations recover automatically.

When the operating system reports waking from sleep or changing networks, call
`DesktopClient.reconnect()`. It starts a fresh connection and interrupts pending calls and
subscription streams, allowing observations and page navigators to recover without waiting for
the old transport's timeouts. Their latest data stays available. Commands are not replayed;
an interrupted command may already have reached the server. Calling it after closure has no effect.

### Reading pages

For page-by-page UI, use [`PagedDataNavigator`](#navigating-paged-data) below. The `Client` methods
in this section are its lower-level building blocks.

Use `readPage()` to read a bounded, ordered result without a subscription, or
`readPageAndObserve()` to keep one page current through a standard observation.
Both send any supplied filters, the order, and a positive limit to the server. The observed
page is reread when matching entities change or are removed, so the retained list stays bounded
and follows the server's ordering.

Ordinary rereads retain the active subscription and status. Notifications received
during a read cause another read, without opening another subscription. Each completed
page is shown while the next read catches up with ongoing changes. Explicit refreshes
can proceed between reads. Read failures retain the last page and follow the observation
failure policy described above.

Implementations of `Client`, including test doubles and decorators, must implement the
`queryFilters: List<CompositeFilter>` overloads of both paging methods. The single-filter overloads delegate to them.

Spine 2 uses `EntityState<I>` and `io.spine.query.EntityColumn<S, V>`. Query conditions use
`CompositeFilter` and the `Filters` factories; generated column accessors such as
`Item.Column.label()` supply the column definitions.

### Navigating paged data

[`PagedDataQuery`](src/main/kotlin/io/spine/chords/client/PagedDataQuery.kt) describes a selection;
[`PagedDataNavigator`](src/main/kotlin/io/spine/chords/client/PagedDataNavigator.kt) loads it and
provides page navigation. The first page follows live changes. Other pages stay fixed until
navigation or retry. Each navigator retains only its current page during loading and errors.

For an entity `Item` with a unique, stable `label` column, describe the selection once:

```kotlin
val query = PagedDataQuery(
    entityClass = Item::class.java,
    queryFilters = emptyList(),
    orderBy = Item.Column.label(),
    direction = Direction.ASCENDING,
    pageSize = 50,
    keyOf = { it.label }
)
```

In Compose, the helper creates and closes the navigator with the composition. Equivalent queries
keep the displayed page; changing the query or client resets it:

```kotlin
@Composable
fun ItemPages(query: PagedDataQuery<Item>, client: Client) {
    val navigator = rememberPagedDataNavigator(query, client)
    Column {
        navigator.items.forEach { Text(it.label) }
        when (val status = navigator.status) {
            DataObservationStatus.Refreshing -> Text("Loading…")
            DataObservationStatus.WaitingForConnection -> Text("Waiting for connection…")
            is DataObservationStatus.Failed -> {
                Text(status.error.message ?: "Could not load items.")
                Button(onClick = navigator::retry) { Text("Retry") }
            }
            else -> Unit
        }
        Button(onClick = navigator::previous, enabled = navigator.canGoPrevious) {
            Text("Previous")
        }
        Button(onClick = navigator::next, enabled = navigator.canGoNext) { Text("Next") }
    }
}
```

The example uses `androidx.compose.foundation.layout.Column` and Material `Button` and `Text`.
Use the opaque `pageKey` to reset scrolling when the displayed page changes.

Use `first()` and `last()` to jump to either end without reading intervening pages. The last
page contains up to `pageSize` items ending with the final matching item. `first()` always opens
the live first page; `last()` does too when the entire selection fits on one page.

Call `seek(key)` with a value of the query's `orderBy` column, as returned by `keyOf`, to open a
page without reading intervening pages. The matching item with that value is included; otherwise
the page starts with the next matching item in display order or is empty. If no matching item
precedes the key, the result is the live first page; otherwise it stays fixed like other pages.
For example, `navigator.seek(item.label)` opens a page at an item's label.

Outside Compose, supply a coroutine scope and close the navigator when finished. Its requests
and connection monitor are children of that scope, so leaving it open prevents the scope from
completing. `use` closes it even when reading fails:

```kotlin
suspend fun readTwoPages(query: PagedDataQuery<Item>, client: Client): List<Item> =
    coroutineScope {
        PagedDataNavigator(query = query, client = client, scope = this).use { navigator ->
            val firstPage = navigator.awaitItems()
            if (navigator.canGoNext) {
                navigator.next()
                firstPage + navigator.awaitItems()
            } else firstPage
        }
    }
```

`awaitItems()` follows the latest requested page and throws terminal read failures. Temporary
connection failures recover automatically; disconnected clients wait for reconnection. Closing
the navigator or client, or cancelling its caller's scope, cancels pending waits. Navigators
sharing a parent coroutine scope can be cancelled together without closing their shared client.
Navigation and result publication are synchronized for use from multithreaded dispatchers.

### Server-aware components

This library also introduces some components that leverage 
the server connectivity:

- [CommandMessageForm](src/main/kotlin/io/spine/chords/client/form/CommandMessageForm.kt) —
  a variant of the `MessageForm` component (introduced in the Chords Proto 
  module), which allows creating custom per-field editors of command messages,
  and has built in means of posting the resulting command to the server.

- [CommandDialog](src/main/kotlin/io/spine/chords/client/layout/CommandDialog.kt) —
  a modal form for constructing and posting a command message.

- [CommandWizard](src/main/kotlin/io/spine/chords/client/layout/CommandWizard.kt) —
  a variant of the `Wizard` component introduced in the Chords Core module,
  which represents a multipage editor for a command message, and allows posting
  the resulting command to the application server.

- etc.

#### Indicating that a command is being posted

`CommandDialog` and `CommandWizard` maintain the `submitting` property that
they inherit from `Dialog` and `Wizard` while a command is being posted and its
consequences are pending. Those base components cover their content with
`ProgressOverlay` while that property is `true`, so both display a progress
indicator and block the covered content without any changes at their usage
sites.

A standalone `CommandMessageForm` has no posting-state property, so it stays
caller-controlled. Wrap it with `ProgressOverlay`, and drive the overlay from
the state that the form's own consequence handlers maintain:

```kotlin
var posting by remember { mutableStateOf(false) }

ProgressOverlay(posting) {
    CommandMessageForm(
        { AuthorizeUser.newBuilder() },
        props = {
            enabled = !posting
            commandConsequences = {
                onBeforePost { posting = true }
                onServerError { posting = false }
                onNetworkError { posting = false }
                onEvent(
                    UserAuthorized::class.java,
                    UserAuthorized.Field.userName(),
                    command.userName
                ) {
                    posting = false
                }
            }
        }
    ) {
        // The form's field editors.
    }
}
```

#### Confirming cancellation of a prefilled command dialog

Set `CommandDialog.initialValue` before displaying the dialog, then use
`dirty` to confirm cancellation while the form differs from its initial values:

```kotlin
val dialog = EditItemDialog().apply {
    initialValue = initialCommand
    onBeforeCancel = {
        !dirty || ConfirmationDialog.showConfirmation {
            message = "Discard your changes?"
        }
    }
}
dialog.open()
```

`onBeforeCancel` handles the Cancel button, window close, and Escape.
Initial values leave `dirty` false. Editing, including invalid or partial input,
sets it to true; restoring all initial values clears it. Standalone
`CommandMessageForm` instances inherit the same property from `MessageForm` and
accept initial values through `value`.

`CommandDialog` requires changed input before submitting by default. Its Submit
button and submission shortcut become available when `dirty` is true and become
unavailable again when the initial input is restored. Set
`submitOnlyWhenDirty = false` for confirmations and forms that can submit their
initial values without edits. Cancellation remains available.

#### Confirming cancellation of a command wizard

A `CommandWizard` starts without an initial command message. Its initial input
comes from field defaults. Its `dirty` property reports differences from those
defaults on any page, with the same comparison rules as `CommandDialog.dirty`.
All pages edit a single command message form, so changes on hidden pages still
count. Restoring all initial values clears `dirty`.

The `Wizard.onBeforeCancel` callback is invoked when the user presses "Cancel",
and returning `false` from it keeps the wizard open. The callback suspends, so
a confirmation can be awaited inside it, and the wizard keeps the entered data
while the confirmation is pending:

```kotlin
val wizard = ImportItemWizard().apply {
    onCloseRequest = { wizardShown = false }
    onBeforeCancel = {
        !dirty || ConfirmationDialog.showConfirmation {
            message = "Discard the data entered so far?"
        }
    }
}
```

Successful submission closes the wizard through `close()`, which doesn't consult
`onBeforeCancel`, so the confirmation above is never displayed after the command
has been posted successfully. `onCloseRequest` is still invoked on both paths,
and remains the callback that removes the wizard from the composition.

#### Handling network errors in command modals

When posting from a `CommandDialog` or `CommandWizard` fails because of a
network communication error, Chords clears the posting state and keeps the
component open by default. The entered form data remains available, and the
user can retry manually after checking whether repeating the command is safe.
Chords does not retry commands automatically.

The default message asks the user to retry after the connection is restored.
Before retrying, the application should account for an uncertain operation
status: a missing acknowledgement does not prove that the server never
accepted the command.

Use `commandConsequencesProps` to customize one component:

```kotlin
commandConsequencesProps = Props {
    closeOnNetworkError = true
    networkErrorMessage = "Connection lost. Please check the operation status."
}
```

Setting `closeOnNetworkError` to `true` requests the previous close-on-error
behavior after the error presentation finishes. A `CommandWizard` closes only
when its host handles `onCloseRequest`.

Use shared defaults to customize all command dialogs and wizards:

```kotlin
override fun SharedDefaultsScope.sharedDefaults() {
    ModalCommandConsequences::class defaultsTo {
        networkErrorMessage = "The server is temporarily unavailable."
        networkErrorPresentation = { error ->
            showMessage(
                if (error.acknowledgementReceived) {
                    "Connection lost while waiting for the operation result."
                } else {
                    networkErrorMessage
                }
            )
        }
    }
}
```

The custom presentation receives `ModalCommandNetworkError`, which contains
the communication exception and whether Chords received an acknowledgement.
Chords still resets the posting state and applies `closeOnNetworkError`.
