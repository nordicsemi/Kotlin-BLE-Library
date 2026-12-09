/*
 * Copyright (c) 2024, Nordic Semiconductor
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without modification, are
 * permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this list of
 * conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice, this list
 * of conditions and the following disclaimer in the documentation and/or other materials
 * provided with the distribution.
 *
 * 3. Neither the name of the copyright holder nor the names of its contributors may be
 * used to endorse or promote products derived from this software without specific prior
 * written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
 * "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED
 * TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A
 * PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
 * HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
 * SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
 * LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA,
 * OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY
 * OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
 * NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE,
 * EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

@file:Suppress("unused")

package no.nordicsemi.kotlin.ble.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import no.nordicsemi.kotlin.ble.client.exception.InvalidAttributeException
import no.nordicsemi.kotlin.ble.client.exception.OperationFailedException
import no.nordicsemi.kotlin.ble.client.exception.PeripheralNotConnectedException
import no.nordicsemi.kotlin.ble.core.Characteristic
import no.nordicsemi.kotlin.ble.core.ConnectionState
import no.nordicsemi.kotlin.ble.core.Environment
import no.nordicsemi.kotlin.ble.core.Peer
import no.nordicsemi.kotlin.ble.core.Service
import no.nordicsemi.kotlin.ble.core.WriteType
import no.nordicsemi.kotlin.ble.core.internal.withCallSite
import no.nordicsemi.kotlin.ble.core.log.Layer
import no.nordicsemi.kotlin.ble.server.LocalServer
import no.nordicsemi.kotlin.ble.server.LocalService
import no.nordicsemi.kotlin.log.Log
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/**
 * Class representing a Bluetooth LE peripheral.
 *
 * @property scope The coroutine scope.
 * @property impl The executor that provides methods to interact with the peripheral.
 * @property name The friendly Bluetooth name of the remote device.
 * The local adapter will automatically retrieve remote names when performing a device scan,
 * and will cache them. This method just returns the name for this device from the cache
 * @property state The connection state of the peripheral, as [StateFlow]. The flow emits a new
 * value whenever the state of the peripheral changes.
 */
abstract class Peripheral<ID: Any, EX: Peripheral.Executor<ID>>(
    /** @hide */
    protected val scope: CoroutineScope,
    /** @hide */
    protected val impl: EX,
): Peer<ID> {
    override var logger: Log.Sink<Layer>?
        get() = impl.logger
        set(logger) {
            impl.logger = logger
        }

    val name: String?
        get() = impl.name

    override val identifier: ID
        get() = impl.identifier

    /** @hide */
    internal val executor = this.impl

    /**
     * Gives the local GATT server of this device, set when the peripheral is created by a central
     * manager. The server may be created when it is first needed, so it is not read earlier.
     *
     * Its services are available to the profiles registered on this peripheral.
     *
     * @hide
     */
    internal var serverProvider: (() -> LocalServer<ID>)? = null

    /**
     * A job that collects GATT events from the peripheral.
     *
     * This is not-null when the device is connected or was connected using auto connect,
     * that is when any GATT event for the device, including connection state change, is expected.
     *
     * It's set to `null` when the peripheral is closed.
     */
    private var gattEventCollector: Job? = null

    /**
     * Whether GATT events are being collected, which means that the peripheral is connected,
     * or the system is reconnecting to it after the link was lost.
     * @hide
     */
    protected val isCollectingGattEvents: Boolean
        get() = gattEventCollector != null

    /**
     * The current state of the peripheral as a state flow.
     */
    val state: StateFlow<ConnectionState>
        field = MutableStateFlow(impl.initialState)
            .also {
                if (impl.initialState.isConnected) {
                    scope.launch {
                        val _ = prepareConnection()
                        startCollectingGattEvents()
                        initiateConnection()
                    }
                }
            }

    /**
     * Updates the [state] of the peripheral.
     *
     * @param transform A function that returns the new state for the current one.
     * @hide
     */
    protected fun updateState(transform: (ConnectionState) -> ConnectionState) = state.update(transform)

    /**
     * A flow of every disconnection of the peripheral, together with its reason.
     *
     * When the connection was started with auto connect, a lost link is reported by [state] as
     * a change from [ConnectionState.Connected] directly to [ConnectionState.Connecting], as the
     * system tries to reconnect. The [ConnectionState.Disconnected] state, and the
     * [reason][ConnectionState.Disconnected.reason] it carries, is skipped. This flow emits the
     * [ConnectionState.Disconnected] state in this case as well, so the app can tell, for example,
     * a timeout ([ConnectionState.Disconnected.Reason.LinkLoss]) from a disconnection initiated
     * by the peripheral ([ConnectionState.Disconnected.Reason.TerminatePeerUser]).
     *
     * Disconnections that make the peripheral change its [state] to
     * [ConnectionState.Disconnected], including the ones requested with [disconnect], are emitted
     * here too. A connection attempt that fails is not reported here: it throws
     * [no.nordicsemi.kotlin.ble.client.exception.ConnectionFailedException] with the reason.
     *
     * This flow does not replay past events: collect it before the link is lost.
     */
    val disconnections: SharedFlow<ConnectionState.Disconnected>
        field = MutableSharedFlow<ConnectionState.Disconnected>(
            extraBufferCapacity = 16,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    /**
     * The ATT MTU (Attribute Protocol Maximum Transfer Unit) negotiated for the connection.
     *
     * The value of this state is `null` if the peripheral is not connected. When the state changes
     * to [ConnectionState.Connected] the flow emits 23 (default MTU) or the value of the negotiated
     * MTU. ATT MTU can be negotiated once per connection.
     *
     * More information about MTU can be found [here](https://punchthrough.com/ble-att-mtu-throughput/).
     *
     * Use [maximumWriteValueLength] to calculate the maximum size of a single write. This method
     * takes into account bytes used for the ATT header for given write type.
     *
     * ### MTU on iOS
     *
     * Due to API limitations, on iOS this may emit 515 even if the negotiated ATT MTU was
     * larger.
     *
     * @see maximumWriteValueLength
     */
    val mtu: StateFlow<Int?> = state
        .flatMapLatest { state ->
            if (state.isConnected) {
                impl.events
                    .filterIsInstance<MtuChanged>()
                    .map { it.mtu }
                    .onStart { emit(currentMtu()) }
            } else {
                flowOf(null)
            }
        }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, initialValue = null)

    /**
     * Returns the current ATT MTU.
     *
     * This method is called when the peripheral is connected to feed [mtu] flow.
     *
     * The default implementation derives the MTU from [maximumWriteValueLength], which is how it is
     * available when the system negotiates it. As the write length is capped at 512 bytes, the
     * result is exact only below 515; for greater MTUs it is the lower bound.
     * Platforms that know the exact value should override this method.
     */
    protected open fun currentMtu(): Int = maximumWriteValueLength(WriteType.WITHOUT_RESPONSE) + 3

    /** Current list of GATT services. */
    private val remoteServices = MutableStateFlow<RemoteServices>(
        value = impl.takeIf { it.initialState == ConnectionState.Connected }?.initialServices
            ?.let { initialServices ->
                RemoteServices.Discovered(initialServices.onEach { it.owner = this })
            }
            ?: RemoteServices.Unknown
    )

    /** Whether the GATT services were discovered, and are available in [services]. */
    protected val hasDiscoveredServices: Boolean
        get() = remoteServices.value is RemoteServices.Discovered

    /**
     * A flag indicating that the services have been discovered.
     *
     * This flag is reset on disconnection and when services are invalidated.
     */
    private var servicesDiscovered = false

    /**
     * A flag indicating that the service discovery was requested.
     */
    private var serviceDiscoveryRequested = false

    /**
     * A coroutine job that is used to start service discovery.
     */
    private var serviceDiscoveryJob: Job? = null

    /**
     * The list of service UUIDs requested for discovery.
     *
     * @see discoverServices
     */
    // TODO Should and when this list be cleared?
    // TODO An empty list means "all services", so [services] without UUIDs is lost when merged
    //  with [services] with UUIDs: after a reconnection only the latter would be discovered
    //  (on platforms with partial discovery). Keep a separate flag for "all".
    private var requestedServiceUuids: List<Uuid> = emptyList()

    /**
     * An interface that provides methods to interact with the peripheral.
     *
     * The implementation should initiate requests and report events using [events] flow.
     *
     * @property environment The environment to use for the connection.
     */
    interface Executor<ID: Any>: Log.IdentifiableEmitter<ID> {
        val environment: Environment

        /** An object that will receive log events generated by the executor. */
        var logger: Log.Sink<Layer>?

        /**
         * The name of the device, if available.
         *
         * The name may change during the lifetime of the peripheral.
         */
        val name: String?

        /** The initial state of the peripheral. */
        val initialState: ConnectionState

        /** The initial services of the peripheral. */
        val initialServices: List<RemoteService>

        /**
         * Executes a GATT request, and repeats it if the system did not, after it failed because
         * the link had to be authenticated or encrypted first.
         *
         * Some systems start bonding when a protected attribute is accessed, hold the request
         * until the bonding finishes, and complete it. Others fail the request, and the client
         * is expected to repeat it. By default, the request is executed once.
         *
         * @param request The request. It may be called twice.
         * @hide
         */
        suspend fun <T> repeatingAfterBonding(request: suspend () -> T): T = request()

        /**
         * Ensures that only one GATT operation of this peripheral is executed at a time.
         *
         * Each peripheral has its own mutex, as the Bluetooth stack allows one outstanding GATT
         * operation per connection. An operation that takes long on one peripheral, like bonding
         * that waits for the user, does not delay the operations of other peripherals.
         *
         * It is separate from the connection lock, as the connection process performs operations
         * itself (e.g. requests the MTU).
         */
        val operationMutex: Mutex

        /** A flow of GATT events from the peripheral. */
        val events: SharedFlow<GattEvent>

        /** Returns true if the connection is closed. */
        val isClosed: Boolean

        /** Returns true it reliable write is in progress. */
        var isReliableWriteEnabled: Boolean

        /**
         * Makes a connection to the peripheral.
         *
         * This method may be called multiple times in case of a retry (when [autoConnect] is `false`).
         *
         * @param autoConnect True to use auto connect feature, false to use direct connection.
         * @param autoMtu True to enable automatic MTU negotiation.
         * @param opportunistic True to enable opportunistic connection.
         * @throws SecurityException If BLUETOOTH_CONNECT permission is denied.
         */
        suspend fun connect(
            autoConnect: Boolean,
            autoMtu: Boolean,
            opportunistic: Boolean = false,
        )

        /**
         * Initiates GATT services discovery.
         *
         * The result should be reported by emitting [ServicesDiscovered] event to [events] flow.
         *
         * @param uuids An optional list of service UUIDs to filter the results.
         * @return True if service discovery was requested successfully; false otherwise.
         * @throws SecurityException If BLUETOOTH_CONNECT permission is denied.
         * @throws OperationFailedException If the operation failed due to a platform error.
         */
        // TODO Partial service discovery (iOS). The platform may discover only the requested
        //  services, and the discovery may be requested multiple times, e.g. HR first and UART
        //  later. The event should then tell which UUIDs it covers (`null` for all, as Android
        //  does), so that [Peripheral] knows what was already requested and doesn't repeat it.
        //  Alternatively, an environment flag could say that partial discovery is supported.
        //  See also [services].
        suspend fun discoverServices(uuids: List<Uuid>): Boolean

        /**
         * Initiates a read of the RSSI value from the peripheral.
         *
         * The result should be reported by emitting [RssiRead] event to [events] flow.
         *
         * @return True if RSSI was requested successfully; false otherwise.
         * @throws SecurityException If BLUETOOTH_CONNECT permission is denied.
         * @throws OperationFailedException If the operation failed due to a platform error.
         */
        suspend fun readRssi(): Boolean

        /**
         * Disconnects from the peripheral.
         *
         * The result should be reported by emitting [ConnectionStateChanged] event
         * to [events] flow.
         *
         * @param reason The reason for disconnection, returned by [ConnectionState.Disconnected.reason].
         * @return True if disconnection was requested successfully; false otherwise.
         * @throws SecurityException If BLUETOOTH_CONNECT permission is denied.
         */
        @IgnorableReturnValue
        suspend fun disconnect(reason: ConnectionState.Disconnected.Reason): Boolean

        /**
         * Closes the connection to the peripheral.
         *
         * @throws SecurityException If BLUETOOTH_CONNECT permission is denied.
         */
        fun close()
    }

    /**
     * Returns `true` if the peripheral is currently connected.
     */
    val isConnected: Boolean
        get() = state.value.isConnected

    /**
     * Returns `true` if the peripheral is disconnected.
     */
    val isDisconnected: Boolean
        get() = state.value.isDisconnected

    /**
     * Waits until the given condition is met.
     *
     * @param timeout The timeout, or [Duration.INFINITE] (default) to wait indefinitely.
     * @param condition The condition to meet, which takes the current state as an argument.
     * @throws TimeoutCancellationException If the timeout is set and the condition is not met.
     * @hide
     */
    @IgnorableReturnValue
    protected suspend fun await(
        action: suspend () -> Unit,
        condition: suspend (ConnectionState) -> Boolean,
        timeout: Duration = Duration.INFINITE,
    ): ConnectionState = withTimeout(timeout) {
        impl.events
            .onSubscription { action() }
            .filterIsInstance<ConnectionStateChanged>()
            .map { it.newState }
            .first { condition(it) }
    }

    /**
     * Executes the given [block] when the peripheral is connected.
     *
     * This method ignores exceptions thrown by [block], so that connection could finish, except
     * a lost link, reported as `false`, and cancellation of the calling coroutine, also by
     * a timeout of an outer `withTimeout`, which is rethrown.
     *
     * @return `false` if the link was lost; `true` otherwise.
     */
    protected suspend fun runCatchingOnConnection(block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: TimeoutCancellationException) {
        // The timeout of a request cancels only the request. If this coroutine was cancelled,
        // for example by a timeout of an outer withTimeout, rethrow its own cancellation: it must
        // end the connection attempt.
        currentCoroutineContext().ensureActive()
        // Ignore the timeout. Initial request may fail, but that should not stop connection.
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: PeripheralNotConnectedException) {
        false
    } catch (e: Exception) {
        // Ignore. The exception was already logged.
        true
    }

    /**
     * Starts collecting GATT events from the peripheral.
     *
     * The implementation may want to continue collecting events after the peripheral disconnects.
     * This may be the case when the connection may automatically get reestablished when the
     * peripheral is again in range. In such cases, the [closeWhenDisconnected] parameter should
     * be set to `false`.
     *
     * The collector subscribes to the events before this method returns.
     *
     * @param closeWhenDisconnected True to close the connection when the peripheral disconnects;
     *        false to keep collecting events.
     * @hide
     */
    protected fun startCollectingGattEvents(closeWhenDisconnected: Boolean = true) {
        assert(gattEventCollector == null) {
            "Previous GATT event collector wasn't nullified before creating a new one"
        }

        gattEventCollector = impl.events
            // Handle each GATT event.
            .onEach { event ->
                // Report the reason of every disconnection, also when the state skips Disconnected.
                if (event is ConnectionStateChanged && event.newState is ConnectionState.Disconnected) {
                    disconnections.tryEmit(event.newState)
                }
                when {
                    // In case of a disconnection event...
                    event is ConnectionStateChanged && event.newState is ConnectionState.Disconnected -> {
                        // ...when the connection was terminated using disconnect() or canceled,
                        // or the closeWhenDisconnected flag was set (no automatic reconnection),
                        // or connection failed due to insufficient authentication (bond info removed from peer),
                        // or the system is known not to reconnect (see isAutoReconnectExpected()),
                        // process the event and cancel the collector.
                        if (closeWhenDisconnected ||
                            event.newState.isUserInitiated ||
                            event.newState.reason is ConnectionState.Disconnected.Reason.InsufficientAuthentication ||
                            !isAutoReconnectExpected(event.newState)) {
                            handle(event)
                            // Close the peripheral and stop collecting the events.
                            close()
                        } else {
                            // If the connection will be retried, switch immediately to Connecting state.
                            // Note: This changes state Connected -> Connecting, without going through
                            //       Disconnected state.
                            handle(ConnectionStateChanged(ConnectionState.Connecting))
                            waitForReconnection()
                        }
                    }
                    // Handle other events.
                    else -> handle(event)
                }
            }
            .onCompletion {
                // If this collector is still the current one, it was cancelled together with
                // the scope, so the peripheral needs to be closed. Otherwise, the peripheral has
                // already been closed, and it may be connecting again. It must not be closed then.
                if (gattEventCollector === currentCoroutineContext()[Job]) {
                    close()
                }
            }
            // Peripheral will also be closed if the scope gets canceled.
            // The collector subscribes to the events right away, not when the scope gets to run it.
            // The events are not replayed, so any event emitted in between, e.g. a disconnection
            // just after the connection was established, would be lost.
            .let { events -> scope.launch(start = CoroutineStart.UNDISPATCHED) { events.collect {} } }
    }

    /**
     * Whether the system is expected to reconnect automatically after the link is lost.
     *
     * When `false`, a lost link is reported as a disconnection, and the peripheral is closed,
     * even if the connection was started with auto connect. The implementation should return
     * `false` when it knows that the system will not reconnect.
     *
     * @param state The state the peripheral disconnected with.
     * @hide
     */
    protected open fun isAutoReconnectExpected(state: ConnectionState.Disconnected): Boolean = true

    /**
     * Called when the link was lost, and the system is expected to reconnect automatically.
     *
     * The implementation may start waiting for the device, if the system does not do it itself.
     * @hide
     */
    protected open suspend fun waitForReconnection() {
        // Empty default implementation.
    }

    /**
     * Cancels collection of GATT events and closes the connection.
     * @hide
     */
    protected fun close() {
        // Cancel the event collector. It is not the current one when it completes, so it will
        // not close the peripheral again, which could be already connecting.
        val collector = gattEventCollector
        gattEventCollector = null
        collector?.cancel()

        handleDisconnection()
        handleClose()
        impl.close()
    }

    /**
     * This method is called when the connection to the peripheral was terminated.
     *
     * It should reset data associated with the connection.
     * @hide
     */
    protected open fun handleDisconnection() {
        invalidateServices()
    }

    /**
     * This method is called when the peripheral is closed.
     *
     * In this state the peripheral is disconnected and will not try to reconnect.
     * @hide
     */
    protected open fun handleClose() {
        // Empty default implementation.
    }

    /**
     * Invalidates current GATT services.
     */
    private fun invalidateServices() {
        remoteServices.value.invalidate()
        remoteServices.update { RemoteServices.Unknown }
        servicesDiscovered = false
        // Note!
        // Don't clear the serviceDiscoveryRequested flag here.
        // It will be cleared when the peripheral is closed.
        // This flag is used to start service discovery when the peripheral reconnects,
        // so that existing observers will get the services.
    }

    /**
     * Handles GATT events.
     *
     * @param event The GATT event to process.
     * @hide
     */
    protected open suspend fun handle(event: GattEvent) {
        when (event) {
            is ConnectionStateChanged -> {
                // If the state didn't change, ignore the event.
                if (state.value == event.newState) {
                    return
                }
                val previousState = state.value
                when (event.newState) {
                    is ConnectionState.Connecting ->
                        if (previousState.isConnected) {
                            logger?.info(Layer.GAP) { "Disconnected from $this, reconnecting" }
                        }
                    is ConnectionState.Connected ->
                        logger?.info(Layer.GAP) { "Connected to $this" }
                    is ConnectionState.Disconnecting -> {}
                    is ConnectionState.Disconnected ->
                        logger?.info(Layer.GAP) { "Disconnected from $this" }
                }
                // Before the state changes to Connected, let the implementation read the data
                // that should be available when the state is reported. If the link was lost in
                // the meantime, skip the state change; the disconnection event is already queued.
                if (event.newState is ConnectionState.Connected && !prepareConnection()) {
                    logger?.warn(Layer.GAP) { "Link lost while preparing the connection to $this" }
                    return
                }
                state.update { event.newState }
                when (event.newState) {
                    is ConnectionState.Connected -> {
                        initiateConnection()
                    }
                    // When the link is lost, a peripheral state may transition from Connected
                    // to Connecting or Disconnected.
                    is ConnectionState.Connecting,
                    is ConnectionState.Disconnected -> {
                        handleDisconnection()
                    }
                    else -> { /* Ignore */ }
                }
            }

            ServicesChanged -> {
                logger?.warn(Layer.GATT) { "Services invalidated" }
                invalidateServices()
                discoverServices(requestedServiceUuids)
            }

            is ServicesDiscovered -> {
                servicesDiscovered = true
                logger?.info(Layer.GATT) { "Services discovered" }
                // Assign the owner to each service, making them valid.
                val services = event.services.onEach { it.owner = this }
                // Search for Service Changed characteristic and enable CCCD.
                // This characteristic notifies about service changes.
                try {
                    services
                        .firstOrNull { it.uuid == Service.GENERIC_ATTRIBUTE_UUID }
                        ?.characteristics
                        ?.firstOrNull { it.uuid == Characteristic.SERVICE_CHANGED }
                        ?.takeIf { it.isSubscribable() }
                        ?.also { logger?.trace(Layer.GATT) { "Enabling Service Changed indications" } }
                        ?.subscribe { logger?.info(Layer.GATT) { "Service Changed indications enabled" } }
                        ?.onEach {
                            // The Service Changed indication is consumed by the system.
                            //
                            // * Android versions since Android 12 will notify the app using
                            //   `onServiceChanged` callback.
                            // * Android versions 8-11 refresh the cache, but do not notify the app.
                            //   However, during service discovery they switch to connection
                            //   interval 7.5 ms (6 units), which only happens during discovery.
                            //   This library detects it, and reports `ServicesChanged` event
                            //   (see NativeGattCallback).
                            // * Android versions prior to 8 also refresh services, but
                            //   they don't have a hidden `onConnectionUpdated` method, so it is
                            //   not possible to detect when the services get invalidated.
                            //
                            // None of the phones we tested (Android 6 - 16) indicated anything
                            // on Service Change characteristic.
                            // However, perhaps older Android versions do not handle SC indication
                            // internally, and will report it to the app, so let's use it to
                            // indicate service change.
                            handle(ServicesChanged)
                        }
                        ?.catch {
                            // This catches an error if isNotifying(true) inside subscribe() fails.
                            // For example, if a peripheral tries to bond, but PIN is incorrect.
                            logger?.warn(Layer.GATT) { "Enabling Service Changed indications failed" }
                        }
                        ?.launchIn(scope)
                } catch (t: Throwable) {
                    // This catches an error if SD is not subscribable or invalidated.
                    // These are thrown before the Flow is created.
                    logger?.warn(Layer.GATT) { "Enabling Service Changed indications failed" }
                }
                // TODO With partial service discovery (iOS) the services should be merged with
                //  the ones already discovered, instead of replacing them. The merge probably
                //  belongs to the executor, which knows the identity of native services (e.g. it
                //  can keep the wrappers of CBService objects and emit the accumulated list), so
                //  that the objects held by the app stay valid. The services can only be
                //  matched by UUID here, which fails for services with the same UUID.
                remoteServices.update { RemoteServices.Discovered(services) }
            }

            is ServiceDiscoveryFailed -> {
                logger?.warn(Layer.GATT) { "Service discovery failed: ${event.reason}" }
                invalidateServices()
                remoteServices.update { RemoteServices.Failed(event.reason) }
            }

            else -> { /* Ignore */ }
        }
    }

    /**
     * This method is called when the link is established, but before the [state] changes to
     * [ConnectionState.Connected].
     *
     * It may be used to read or negotiate data that should be ready when the state is reported.
     * It is called for each connection, including automatic reconnections.
     *
     * Note, that event collection may not yet be started, so operations should not rely on
     * the [handle] to work.
     *
     * @return `false` if the link was lost during preparation; `true` otherwise.
     * @hide
     */
    protected open suspend fun prepareConnection(): Boolean = true

    /**
     * This method is called when the peripheral is connected, after the [state] has changed to
     * [ConnectionState.Connected].
     * @hide
     */
    protected open suspend fun initiateConnection() {
        // If services are observed, start service discovery.
        // This may happen when services() was called before the peripheral connected.
        if (serviceDiscoveryRequested) {
            discoverServices(requestedServiceUuids)
        }
    }

    /**
     * Initiates service discovery on the peripheral.
     *
     * This method does nothing if [servicesDiscovered] is `true`.
     */
    // TODO With partial service discovery (iOS) it should also be called when [services] asks
    //  for UUIDs that haven't been requested yet, even if [servicesDiscovered] is `true`.
    //  On Android a single discovery returns all services, so nothing is requested twice.
    private fun discoverServices(uuids: List<Uuid>) {
        if (servicesDiscovered || serviceDiscoveryJob?.isActive == true) {
            return
        }
        serviceDiscoveryJob = scope.launch {
            impl.operationMutex.withLock {
                try {
                    impl.events
                        .onSubscription {
                            logger?.trace(Layer.GATT) { "Discovering services" }
                            remoteServices.update { RemoteServices.Discovering }
                            if (!isConnected || !impl.discoverServices(uuids)) {
                                throw PeripheralNotConnectedException()
                            }
                        }
                        .takeWhile { !it.isDisconnectionEvent }
                        .filterIsInstance<ServiceDiscoveryCompleted>()
                        .firstOrNull()
                        ?: throw PeripheralNotConnectedException()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: PeripheralNotConnectedException) {
                    remoteServices.update { RemoteServices.Unknown }
                } catch (e: Exception) {
                    remoteServices.update { RemoteServices.Failed(RemoteServices.Failed.Reason.InternalError) }
                    logger?.error(Layer.GATT) { "Discovering services failed: ${e.message}" }
                }
            }
        }
    }

    /**
     * Forces closing the connection.
     *
     * This method should be called when the manager was closed or Bluetooth was disabled.
     */
    internal fun forceClose() {
        if (impl.isClosed) {
            return
        }

        if (state.value !is ConnectionState.Disconnected) {
            state.update {
                ConnectionState.Disconnected(ConnectionState.Disconnected.Reason.TerminateLocalHost)
            }
        }
        close()
    }

    // Public API implementation

    /**
     * Returns a flow emitting [RemoteServices] events.
     *
     * ## Overview
     *
     * This method is the main entry point to discover GATT services on the peripheral and observe
     * changes in the services. It returns a flow that emits the current state of service discovery
     * process, which can be observed to get the list of services when they are discovered, or to
     * handle errors when service discovery fails.
     *
     * Note, that the flow may emit [RemoteServices.Discovered] state multiple times, for example
     * when the peripheral reconnects or when the services get invalidated and rediscovered.
     * This is not a one-time operation, but a continuous observation of the services on the peripheral.
     *
     * ## State machine
     *
     * Initially, the state is [Unknown][RemoteServices.Unknown]. Shortly after calling [services]
     * the flow will emit [Discovering][RemoteServices.Discovering] state, followed by
     * [Discovered][RemoteServices.Discovered] state, or (unlikely) [Failed][RemoteServices.Failed]
     * state, where the reason of the failure is given as a parameter
     * [Failed.reason][RemoteServices.Failed.reason].
     *
     * When in [Discovered][RemoteServices.Discovered] or [Failed][RemoteServices.Failed], and the
     * service will get invalidated, either due to a disconnection or Service Change indication
     * sent from the remote peripheral, the state will transition to [Unknown][RemoteServices.Unknown].
     *
     * A disconnection during [Discovering][RemoteServices.Discovering] also returns the state to
     * [Unknown][RemoteServices.Unknown]. While the peripheral is not connected, the state stays
     * [Unknown][RemoteServices.Unknown]: the discovery starts (again) only when the peripheral
     * connects.
     *
     * Service change will automatically request service discovery, which, when complete, will emit
     * [Discovered][RemoteServices.Discovered] state with new set of services.
     *
     * ```
     *                            (Initial state)
     *                                   │
     *         ┌───────────────>      Unknown     <────────────────┐
     *         │                      │    ↑                      │
     *  (disconnection)               │    │               (disconnection)
     *         │  (discovery started) │    │ (disconnection)      │
     *         │                      ↓    │                      │
     *      Failed <── (failure) ─── Discovering ─── (done) ──> Discovered
     *
     * ```
     *
     * @param uuids An optional list of service UUID to filter the results. If empty, all services
     *        will be returned. Some platforms may do partial service discovery and return only
     *        services with given UUIDs.
     * @return A state flow with the current state of service discovery process. If the method
     * was called with a [uuids] filter, the [RemoteServices.Discovered] state will contain only
     * services with given UUIDs, otherwise it will contain all services returned by the
     * system. If the returned list is empty, the service was not found on the peripheral.
     */
    fun services(uuids: List<Uuid> = emptyList()): StateFlow<RemoteServices> {
        // Mark that service discovery was requested. This is useful when the peripheral
        // reconnects but the services observer was already set.
        serviceDiscoveryRequested = true
        requestedServiceUuids = (requestedServiceUuids + uuids).distinct()

        // First call to this method triggers service discovery.
        // TODO With partial service discovery (iOS) a later call with other UUIDs should request
        //  the discovery of UUIDs that haven't been covered yet. Currently, the services that
        //  were not requested by the first call are never discovered, and the filtered flow
        //  below reports an empty list (as if they were not found).
        if (isConnected && remoteServices.value == RemoteServices.Unknown) {
            discoverServices(uuids)
        }

        // If there is no filter, return the original flow.
        if (uuids.isEmpty()) {
            return remoteServices.asStateFlow()
        }

        // If there is a filter, create a new flow that will emit filtered services only.
        val filteredState = remoteServices.value.filteredBy(uuids)
        return remoteServices
            .map { it.filteredBy(uuids) }
            .stateIn(scope, SharingStarted.Lazily, filteredState)
    }

    /**
     * Registers a profile implementation that runs when the specified GATT service is discovered.
     *
     * A convenience overload of [profile] that suspends only to obtain the current coroutine
     * scope, so [block] is canceled together with the calling coroutine instead of a `scope`
     * managed by the caller. See the [profile] overload taking an explicit `scope` parameter for
     * the full documentation - behavior, validation rules and an example.
     *
     * @param serviceUuid The UUID of the profile service.
     * @param required Whether the service is required. In example, a Heart Rate app may require
     * a Heart Rate Service, but also support an optional Battery Service to indicate the battery
     * level.
     * @param name An optional name of the profile, used only in log messages. This is useful when
     * an app registers multiple profiles, to easily distinguish them in logs.
     * @param block The profile implementation.
     */
    suspend fun profile(
        serviceUuid: Uuid,
        required: Boolean = true,
        name: String? = null,
        block: suspend CoroutineScope.(ProfileServices<RemoteService>) -> Unit,
    ) {
        // Get the current context. This will allow creating a scope, that will get closed
        // together with the outer scope.
        val context = currentCoroutineContext()
        val userScope = CoroutineScope(context)

        profile(userScope, serviceUuid, required, name, block)
    }

    /**
     * Registers a profile implementation that runs when the specified GATT service is discovered.
     *
     * ## Overview
     *
     * Decouples the Bluetooth LE profile interface from application logic, allowing each
     * device feature (profile) to run in its own coroutine.
     *
     * Multiple profiles can be added by calling this method once for each service,
     * i.e. Battery Profile and Heart Rate Profile.
     *
     * The provided [block] is launched on a child coroutine in the given [scope] when a matching
     * [RemoteService] is emitted by the [services] flow. The launched job is canceled when
     * the peripheral disconnects (the cancellation cause is [PeripheralNotConnectedException])
     * or when the job completes. When the `block` finishes (normally or exceptionally) the
     * peripheral will be disconnected (with the reason [Success][ConnectionState.Disconnected.Reason.Success]).
     *
     * ## Services
     *
     * As `profile` is using [services] under the hood, it is safe and recommended to call this method
     * before connecting the peripheral.
     *
     * The [block] will be called every time the services are discovered,
     * which may happen multiple times (e.g. when the peripheral reconnects, or when the service
     * gets invalidated and rediscovered). To stop observing services cancel the [scope].
     *
     * If multiple services share the same [serviceUuid], only the first one is passed to `block`.
     *
     * ## Validation
     *
     * The [block] is called with a [ProfileServices] describing the outcome of service discovery:
     * [Found][ProfileServices.Found] when the service was found, or
     * [Unsupported][ProfileServices.Unsupported]/[Failed][ProfileServices.Failed]
     * otherwise. If the profile was marked as [required] and the service is not found, or
     * discovery fails, the connection will be terminated (right after `block` returns) with
     * reason [RequiredServiceNotFound][ConnectionState.Disconnected.Reason.RequiredServiceNotFound].
     *
     * As there is no separate validation step for this overload, `block` is also responsible for
     * rejecting a service found to be structurally invalid: throwing [IllegalArgumentException]
     * or [NoSuchElementException] while handling [Found][ProfileServices.Found] is treated
     * exactly like the service not being found in the first place. Any other exception - or
     * either of these two, thrown while handling
     * [Unsupported][ProfileServices.Unsupported]/[Failed][ProfileServices.Failed] - is logged and
     * does not affect the connection; it is not rethrown, so it cannot cancel [scope] or any
     * other profile registered on it.
     *
     * ## Block completion
     *
     * The device will NOT be disconnected when the [block] ends, unless the situation described
     * in the Validation section.
     *
     * ## Example
     *
     * In this example, the app is connecting to a Heart Rate device with an optional Sensor Location
     * and HR Control Point characteristics. It updates the UI using `locationFlow` and
     * receives Reset button events using `resetButtonEvents`.
     *
     * ```kotlin
     * // Helper methods.
     * val RemoteService.heartRateMeasurement: RemoteCharacteristic? = characteristics
     *    .firstOrNull { it.uuid = HeartRateProfile.heartRateMeasurementUuid }
     * val RemoteService.heartRateControlPoint: RemoteCharacteristic? = characteristics
     *    .firstOrNull { it.uuid = HeartRateProfile.heartRateControlPointUuid }
     * val RemoteService.bodySensorLocation: RemoteCharacteristic? = characteristics
     *    .firstOrNull { it.uuid = HeartRateProfile.bodySensorLocationUuid }
     *
     * // LBS profile implementation.
     * peripheral.profile(
     *    scope = scope,
     *    serviceUuid = HeartRateProfile.heartRateServiceUuid,
     *    required = true,
     *    name = "Heart Rate Profile",
     * ) { result ->
     *    // Handle the case where the service is not (yet, or ever) available.
     *    val hrmService = when (result) {
     *       is ProfileServices.Found -> result.services
     *       is ProfileServices.Unsupported,
     *       is ProfileServices.Failed -> return@profile
     *    }
     *
     *    // 1. Validate the service.
     *
     *    // HRM characteristic is required.
     *    val hrMeasurement = requireNotNull(hrmService.heartRateMeasurement) {
     *       "HRM characteristic not found"
     *    }
     *    require(hrMeasurement.isSubscribable()) {
     *       "HRM characteristic must have the NOTIFY property"
     *    }
     *    // Other characteristics are optional.
     *    val hrControlPoint = hrmService.heartRateControlPoint
     *    val bodySensorLocation = hrmService.bodySensorLocation
     *
     *    // 2. Initialize the profile.
     *
     *    // Read the sensor location characteristic.
     *    val location = bodySensorLocation?.read()
     *       .map { it.toBodySensorLocation() }
     *       ?: BodySensorLocation.NOT_SUPPORTED
     *    locationFlow.update { location }
     *
     *    // Subscribe to the Heart Rate Measurement characteristic.
     *    hrMeasurement
     *       .subscribe {
     *          // Set up the (optional) Control Point when HRM subscription is complete:
     *          hrControlPoint?.let { cp ->
     *              resetButtonEvents
     *                  .onEach {
     *                     cp.write(HeartRateControlPoint.RESET)
     *                  }
     *                  // Note, that the collection is launched in the profile scope,
     *                  // not the outer scope.
     *                  .launchIn(this)
     *          }
     *       }
     *       .onEach {
     *          // Update UI or something.
     *       }
     *       .launchIn(this)
     * }
     * ```
     *
     * @param scope The coroutine scope to launch the user block in.
     * @param serviceUuid The UUID of the profile service.
     * @param required Whether the service is required by the app. In example, a Heart Rate app
     * may require a Heart Rate Service, but also support an optional Battery Service to indicate
     * the battery level.
     * @param name An optional name of the profile, used only in log messages. This is useful when
     * an app registers multiple profiles, to easily distinguish them in logs.
     * @param block The profile implementation.
     */
    fun profile(
        scope: CoroutineScope,
        serviceUuid: Uuid,
        required: Boolean = true,
        name: String? = null,
        block: suspend CoroutineScope.(ProfileServices<RemoteService>) -> Unit,
    ) = profile(
        scope = scope,
        requiredServiceUuids = listOf(serviceUuid),
        required = required,
        name = name,
    ) { result ->
        block(result.map { it.first() })
    }

    /**
     * Registers a profile implementation that runs when the specified GATT services are discovered.
     *
     * A convenience overload of [profile] that suspends only to obtain the current coroutine
     * scope, so [block] is canceled together with the calling coroutine instead of a `scope`
     * managed by the caller. See the [profile] overload taking an explicit `scope` parameter for
     * the full documentation - behavior, validation rules and an example.
     *
     * @param requiredServiceUuids The list of UUIDs of the GATT services required by the profile.
     * @param optionalServiceUuids The list of UUIDs of the optional GATT services.
     * @param required Whether support for this profile is required by the app. In example,
     * a Heart Rate app may require a Heart Rate Profile, but also support an optional
     * Battery Profile to indicate the battery level. If `true` (default), and at least one of the
     * required services is not found on the peripheral, the connection will be terminated with reason
     * [RequiredServiceNotFound][ConnectionState.Disconnected.Reason.RequiredServiceNotFound].
     * If `false`, [block] is still called (with [Unsupported][ProfileServices.Unsupported] or
     * [Failed][ProfileServices.Failed]), but the connection won't be terminated.
     * @param name An optional name of the profile, used only in log messages. This is useful when
     * an app registers multiple profiles, to easily distinguish them in logs.
     * @param block The profile implementation.
     */
    suspend fun profile(
        requiredServiceUuids: List<Uuid>,
        optionalServiceUuids: List<Uuid> = emptyList(),
        required: Boolean = true,
        name: String? = null,
        block: suspend CoroutineScope.(ProfileServices<List<RemoteService>>) -> Unit,
    ) {
        // Get the current context. This will allow creating a scope, that will get closed
        // together with the outer scope.
        val context = currentCoroutineContext()
        val userScope = CoroutineScope(context)

        profile(userScope, requiredServiceUuids, optionalServiceUuids, required, name, block)
    }

    /**
     * Registers a profile implementation that runs when the specified GATT services are discovered.
     *
     * ## Overview
     *
     * Decouples the Bluetooth LE profile interface from application logic, allowing each
     * device feature (profile) to run in its own coroutine.
     *
     * Multiple profiles can be added by calling this method once for each group of services,
     * i.e. Battery Profile and Heart Rate Profile.
     *
     * Note, that this overload of the `profile` method returns all [RemoteService]s matching
     * any of the [requiredServiceUuids] or [optionalServiceUuids], even if multiple instances
     * of the same service were discovered.
     *
     * The provided [block] is launched on a child coroutine in the given [scope] every time the
     * [services] flow resolves the profile's services, with the outcome as its parameter:
     * [Found][ProfileServices.Found], [Unsupported][ProfileServices.Unsupported] or
     * [Failed][ProfileServices.Failed]. The coroutine lives as long as that outcome holds: it is
     * canceled when the peripheral disconnects (the cancellation cause is
     * [PeripheralNotConnectedException]), when the services are invalidated (cause is
     * [InvalidAttributeException]), and before the block is called again for a new outcome.
     * A `finally` block is therefore the place to undo whatever was set up for the previous one.
     *
     * Note, that the block keeps running after it returns, until it is canceled. The coroutine
     * is started undispatched, so everything the block does before its first suspension point
     * happens before the [services] flow moves on.
     *
     * Invocations never overlap: the next outcome is reported only after the previous invocation
     * has completed, including its `finally` blocks. Cleanup must therefore not wait for the
     * services to be resolved again, as that would be waiting for itself.
     *
     * ## Services
     *
     * As `profile` is using [services] under the hood, it is safe and recommended to call this method
     * before connecting the peripheral.
     *
     * The [block] will be called every time the services are discovered,
     * which may happen multiple times (e.g. when the peripheral reconnects, or when the service
     * gets invalidated and rediscovered). To stop observing services cancel the [scope].
     *
     * ## Validation
     *
     * The [block] is called with a [ProfileServices] describing the outcome of service discovery:
     * [Found][ProfileServices.Found] when all required services were found, or
     * [Unsupported][ProfileServices.Unsupported]/[Failed][ProfileServices.Failed]
     * otherwise. If the profile was marked as [required] and at least one required service is
     * not found, or discovery fails, the connection will be terminated (right after `block`
     * returns) with reason
     * [RequiredServiceNotFound][ConnectionState.Disconnected.Reason.RequiredServiceNotFound].
     *
     * As there is no separate validation step for this overload, `block` throwing
     * [IllegalArgumentException] or [NoSuchElementException] while handling
     * [Found][ProfileServices.Found] is the only way to reject services found to be structurally
     * invalid, and is treated exactly like the services not being found in the first place - it
     * is the only code running for `Found`. [Profile] gets a safer variant of this, since it can
     * run its synchronous [Profile.prepare] check before committing to `Found` at all, downgrading
     * a rejection to [Unsupported][ProfileServices.Unsupported] instead - see
     * [Profile.unsupported]. Any other exception - or either of these two, thrown while handling
     * [Unsupported][ProfileServices.Unsupported]/[Failed][ProfileServices.Failed] - is logged and
     * does not affect the connection; it is not rethrown, so it cannot cancel [scope] or any
     * other profile registered on it.
     *
     * ## Block completion
     *
     * The device will NOT be disconnected when the [block] ends, unless the situation described
     * in the Validation section.
     *
     * ## Example
     *
     * In this example, the app is connecting to a Heart Rate device with an optional Sensor Location
     * and HR Control Point characteristics. It updates the UI using `locationFlow` and
     * receives Reset button events using `resetButtonEvents`.
     *
     * ```kotlin
     * // Helper methods.
     * val List<RemoteService>.linkLossService: RemoteService? = services
     *    .firstOrNull { it.uuid = ProximityProfile.linkLossServiceUuid }
     * val List<RemoteService>.immediateAlertService: RemoteService? = services
     *    .firstOrNull { it.uuid = ProximityProfile.immediateAlertServiceUuid }
     * val List<RemoteService>.txPowerService: RemoteService? = services
     *    .firstOrNull { it.uuid = ProximityProfile.txPowerServiceUuid }
     *
     * val RemoteService.alertLevel: RemoteCharacteristic? = characteristics
     *    .firstOrNull { it.uuid = ProximityProfile.alertLevelUuid }
     * val RemoteService.txPowerLevel: RemoteCharacteristic? = characteristics
     *    .firstOrNull { it.uuid = ProximityProfile.txPowerLevelUuid }
     *
     * // Proximity profile implementation.
     * peripheral.profile(
     *    scope = scope,
     *    requiredServiceUuids = listOf(
     *       ProximityProfile.linkLossServiceUuid
     *    ),
     *    optionalServiceUuids = listOf(
     *       ProximityProfile.immediateAlertServiceUuid,
     *       ProximityProfile.txPowerServiceUuid,
     *    ),
     *    required = true,
     *    name = "Proximity",
     * ) { result ->
     *    // Handle the case where the required service is not (yet, or ever) available.
     *    val services = when (result) {
     *       is ProfileServices.Found -> result.services
     *       is ProfileServices.Unsupported,
     *       is ProfileServices.Failed -> return@profile
     *    }
     *
     *    // 1. Validate the services.
     *
     *    // Link Loss Service is required.
     *    val linkLossAlertLevel = requireNotNull(services.linkLossService?.alertLevel) {
     *       "Link Loss Alert Level characteristic not found"
     *    }
     *    require(linkLossAlertLevel.isWritable()) {
     *       "Link Loss Alert Level characteristic must have the WRITE property"
     *    }
     *
     *    // Other services are optional, but can only be used when both are found.
     *    val immediateAlertService = services.immediateAlertService
     *    val txPowerService = services.txPowerService
     *    val optionalServicesSupported = immediateAlertService != null && txPowerService != null
     *
     *    // [...]
     *
     *    // 2. Initialize the profile.
     *
     *    // Write Link Loss Alert Level.
     *    linkLossAlertLevel?.write(ProximityProfile.ALERT_HIGH)
     *
     *    // Set up immediate alert.
     *    // Note, that the collection is launched in the profile scope, not the outer scope.
     *    if (optionalServicesSupported) {
     *       buttonState
     *          .onEach {
     *             immediateAlertService?.alertLevel?.let { level ->
     *                level.write(ProximityProfile.ALERT_HIGH)
     *             }
     *          }
     *          .launchIn(this)
     *    }
     * }
     * ```
     *
     * @param scope The coroutine scope to launch the user block in.
     * @param requiredServiceUuids The list of UUIDs of the GATT services required by the profile.
     * @param optionalServiceUuids The list of UUIDs of the optional GATT services.
     * @param required Whether support for this profile is required by the app. In example,
     * a Heart Rate app may require a Heart Rate Profile, but also support an optional
     * Battery Profile to indicate the battery level. If `true` (default), and at least one of the
     * required services is not found on the peripheral, the connection will be terminated with reason
     * [RequiredServiceNotFound][ConnectionState.Disconnected.Reason.RequiredServiceNotFound].
     * If `false`, [block] is still called (with [Unsupported][ProfileServices.Unsupported] or
     * [Failed][ProfileServices.Failed]), but the connection won't be terminated.
     * @param name An optional name of the profile, used only in log messages. This is useful when
     * an app registers multiple profiles, to easily distinguish them in logs.
     * @param block The profile implementation.
     */
    fun profile(
        scope: CoroutineScope,
        requiredServiceUuids: List<Uuid>,
        optionalServiceUuids: List<Uuid> = emptyList(),
        required: Boolean = true,
        name: String? = null,
        block: suspend CoroutineScope.(ProfileServices<List<RemoteService>>) -> Unit,
    ) = profileImpl(scope, requiredServiceUuids, optionalServiceUuids, required, name, validate = null, block)

    /**
     * Shared implementation of every `profile` overload.
     *
     * @param validate An optional synchronous check run against the resolved services before
     * committing to [Found][ProfileServices.Found]. If it throws [IllegalArgumentException] or
     * [NoSuchElementException], the outcome is downgraded to
     * [Unsupported][ProfileServices.Unsupported], exactly as if the services had not been found -
     * this exists so [Profile.prepare] can reject services safely: running it here, before
     * [block] is ever invoked for this discovery, means the outcome is already decided by the
     * time [block] runs, so an [Unsupported][ProfileServices.Unsupported] invocation is free to
     * `awaitCancellation()` without racing a required disconnect that would otherwise be
     * waiting on it to return (see [Profile.unsupported]).
     */
    private fun profileImpl(
        scope: CoroutineScope,
        requiredServiceUuids: List<Uuid>,
        optionalServiceUuids: List<Uuid> = emptyList(),
        required: Boolean = true,
        name: String? = null,
        validate: ((List<RemoteService>) -> Unit)? = null,
        block: suspend CoroutineScope.(ProfileServices<List<RemoteService>>) -> Unit,
    ) {
        val name = name ?: "Profile"
        require(requiredServiceUuids.isNotEmpty()) { "$name: Service UUIDs list cannot be empty" }

        /**
         * The job executing the user block for the most recently reported state.
         *
         * The block is given the scope of this job, so it may launch coroutines that live as
         * long as the reported state does. The job is canceled when the state changes, when the
         * services get invalidated (i.e. on disconnect), or when the outer scope is canceled,
         * letting the implementation release in a `finally` block whatever it acquired.
         */
        var userJob: Job? = null

        /**
         * Cancels the job executing the user block, if any, and awaits its completion.
         *
         * Awaiting guarantees that the block has finished handling the previous state before
         * the next one is reported, so no two invocations overlap.
         *
         * @param cause The cancellation cause, or null for none.
         */
        suspend fun cancelUserJob(cause: Throwable? = null) {
            userJob?.let { job ->
                job.cancel(cause?.let { CancellationException(it) })
                job.join()
            }
            userJob = null
        }

        /**
         * Reports the given state to the user block in a new job, canceling the one executing
         * the block for the previous state.
         *
         * The block is started [undispatched][CoroutineStart.UNDISPATCHED], so that everything
         * it does before its first suspension point completes before this method returns, just
         * as if it were called directly. Reporting a state therefore stays synchronous with
         * observing it, while the block also gets a scope and a lifetime.
         */
        suspend fun report(services: ProfileServices<List<RemoteService>>) {
            // Reporting a new state means the services have been resolved again, so any
            // attribute the previous invocation was using has been replaced.
            cancelUserJob(InvalidAttributeException())
            userJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    block(services)
                    // Keep the job alive until the reported state changes, so that the block
                    // can use its scope for as long as that state holds.
                    awaitCancellation()
                } catch (e: CancellationException) {
                    // Rethrow cancellation exceptions, without any action.
                    throw e
                } catch (e: Exception) {
                    // The implementation may use require(...)/first(...) methods to verify
                    // the services. Catch them and report as if the service was not found.
                    // If the validation was already done, skip it, as it would go to Unsupported
                    // before.
                    val alreadyHandled = validate != null || services !is ProfileServices.Found
                    if (!alreadyHandled && (e is IllegalArgumentException || e is NoSuchElementException)) {
                        logger?.warn(Layer.GATT, e) { "$name: Validation failed" }
                        if (required) {
                            disconnect(ConnectionState.Disconnected.Reason.RequiredServiceNotFound)
                        }
                    } else {
                        // An unexpected failure in the profile's own implementation. Contained
                        // here - logged, but not rethrown, so it cannot cancel the (possibly
                        // shared) outer scope or any sibling profile registered on it.
                        logger?.error(Layer.GATT, e) { "$name: Block failed with exception" }
                    }
                }
            }
        }

        services(requiredServiceUuids + optionalServiceUuids)
            // The services flow will initially emit "Unknown" (as the services are not discovered yet).
            // Upon successful connection the flow will emit "Discovering" followed by:
            // 1. Discovered - when service discovery was successful.
            // 2. Unknown - when the device disconnected before service discovery finished.
            // 3. Failed - when service discovery failed, giving the reason as a parameter.
            //
            // Note, that disconnection during service discovery will transition the state to Unknown,
            // not to Failed. This is to ensure, that whenever the device is disconnected, the
            // services state is the same.
            .onEach { state ->
                when (state) {
                    is RemoteServices.Unknown -> {
                        // When the services get invalidated, of the device gets disconnected,
                        // cancel the user job (if running).
                        val cause = if (isConnected) InvalidAttributeException() else PeripheralNotConnectedException()
                        cancelUserJob(cause)
                        // Do not cancel the user scope here. The device may get reconnected.
                        // User scope is continuing observing the services.
                    }
                    is RemoteServices.Discovered -> {
                        // When services are discovered, check if all required services were discovered.
                        val missingServices = requiredServiceUuids.filter { serviceUuid ->
                            state.services.none { service -> service.uuid == serviceUuid }
                        }
                        // Also run the (optional) synchronous validation check, before committing
                        // to Found. A failure here is indistinguishable from a missing service.
                        val validationFailure = if (missingServices.isEmpty()) {
                            try {
                                validate?.invoke(state.services)
                                null
                            } catch (e: NoSuchElementException) {
                                IllegalArgumentException(e)
                            } catch (e: IllegalArgumentException) {
                                e
                            }
                        } else null
                        if (missingServices.isEmpty() && validationFailure == null) {
                            // If the GATT services were found and validated, report them to the user block.
                            report(ProfileServices.Found(state.services))
                        } else {
                            // If any required service was not found, or validation rejected the
                            // ones that were, report it and, if required, disconnect.
                            if (validationFailure != null) {
                                logger?.warn(Layer.GATT, validationFailure) { "$name: Validation failed" }
                            }
                            report(ProfileServices.Unsupported)
                            if (required) {
                                if (missingServices.isNotEmpty()) {
                                    logger?.warn(Layer.GATT) { "$name: Required services not supported (missing: $missingServices)" }
                                }
                                disconnect(ConnectionState.Disconnected.Reason.RequiredServiceNotFound)
                            }
                            // Otherwise, do not disconnect or cancel the user scope.
                            // The device may change its services and the Discovered state
                            // may be emitted again.
                        }
                    }
                    is RemoteServices.Failed -> {
                        logger?.error(Layer.GATT) { "$name: Service discovery failed (reason: ${state.reason})" }
                        // Service discovery failure is a peripheral-wide problem: we don't know
                        // whether the required services are actually present or not, only that
                        // discovery itself broke. Report it, and disconnect only if required,
                        // exactly like a missing service above; do not force a disconnect for
                        // optional profiles, consistent with what services() does on its own.
                        report(ProfileServices.Failed(state.reason))
                        if (required) {
                            // TODO Is RequiredServiceNotFound the correct reason here?
                            disconnect(ConnectionState.Disconnected.Reason.RequiredServiceNotFound)
                        }
                    }
                    else -> { /* Ignore */ }
                }
            }
            .launchIn(scope)
    }

    /**
     * Registers a profile implementation that runs when the specified GATT services are discovered.
     *
     * A convenience overload of [profile] that suspends only to obtain the current coroutine
     * scope, so the profile is executed in a coroutine canceled together with the calling
     * coroutine instead of a `scope` managed by the caller. See the [profile] overload taking an
     * explicit `scope` parameter for the full documentation - behavior, validation rules and an
     * example.
     *
     * @param profile The profile implementation. Its [prepare][Profile.prepare] and
     * [initialize][Profile.initialize] methods are called when the services are found; otherwise
     * its [unsupported][Profile.unsupported] or [failed][Profile.failed] method
     * is called instead (see [ProfileServices]).
     * @param required Whether support for this profile is required by the app.
     */
    suspend fun profile(profile: Profile, required: Boolean = true) {
        // Get the current context. This will allow creating a scope, that will get closed
        // together with the outer scope.
        val context = currentCoroutineContext()
        val userScope = CoroutineScope(context)

        profile(userScope, profile, required)
    }

    /**
     * Registers a profile implementation that runs when the specified GATT services are discovered.
     *
     * ## Overview
     *
     * Decouples the Bluetooth LE profile interface from application logic, allowing each
     * device feature (profile) to run in its own coroutine.
     *
     * Multiple profiles can be added by calling this method once for each service,
     * i.e. Battery Profile and Heart Rate Profile.
     *
     * This method suspends only to get the current coroutine scope using [currentCoroutineContext].
     * The profile is executed in a child coroutine.
     *
     * ## Services
     *
     * As `profile` is using [services] under the hood, it is safe and recommended to call this method
     * before connecting the peripheral.
     *
     * The profile will be executed every time the services are discovered,
     * which may happen multiple times (e.g. when the peripheral reconnects, or when the service
     * gets invalidated and rediscovered). To stop observing services cancel the [scope].
     *
     * ## Validation
     *
     * The profile's [prepare][Profile.prepare] and [initialize][Profile.initialize] methods are
     * called when all required services were found and accepted by [prepare][Profile.prepare];
     * otherwise its [unsupported][Profile.unsupported]/[failed][Profile.failed] method is called
     * instead (see [ProfileServices]) - this includes the case where [prepare][Profile.prepare]
     * itself rejects the services, by throwing [IllegalArgumentException] or
     * [NoSuchElementException], which is treated exactly like the services not being found. If
     * the profile was marked as [required] and at least one required service is not found or
     * accepted, or discovery fails, the connection will be terminated (right after
     * [unsupported][Profile.unsupported]/[failed][Profile.failed] returns) with reason
     * [RequiredServiceNotFound][ConnectionState.Disconnected.Reason.RequiredServiceNotFound].
     * Unlike [prepare][Profile.prepare], [initialize][Profile.initialize],
     * [unsupported][Profile.unsupported] and [failed][Profile.failed] have no "throw this to
     * reject" contract - if any of them throws, it is only logged and does not affect the
     * connection; it is not rethrown, so it cannot cancel [scope] or any other profile registered
     * on it.
     *
     * See [Profile] for how to implement one: [Profile], [Profile.Simple] and
     * [Profile.MultiService] have examples.
     *
     * ## Local services
     *
     * A [Profile] that has [local services][Profile.localServiceUuids] also uses them. It is started
     * when the required remote services were discovered and all of its
     * [local services][Profile.localServiceUuids] are available in the local server of
     * the central manager, see [CentralManager.server]. If the local services are not available
     * yet, the profile waits for them.
     * The services are defined by the application, when it sets up the local server, and they are
     * the views for this peripheral, see [LocalServer.services].
     *
     * @param scope The coroutine scope to launch the user block in.
     * @param profile The profile implementation. Its [prepare][Profile.prepare] and
     * [initialize][Profile.initialize] methods are called when the services are found; otherwise
     * its [unsupported][Profile.unsupported] or [failed][Profile.failed] method
     * is called instead (see [ProfileServices]).
     * @param required Whether support for this profile is required by the app.
     * @throws IllegalStateException if the profile needs local services, but the peripheral was
     * not obtained from a central manager, which provides the local server.
     */
    fun profile(scope: CoroutineScope, profile: Profile, required: Boolean = true) {
        check(profile.localServiceUuids.isEmpty() || serverProvider != null) {
            "${profile.name ?: "Profile"} needs local services, but the peripheral has no central manager"
        }
        if (profile.localServiceUuids.isEmpty()) {
            profileImpl(
                scope = scope,
                requiredServiceUuids = profile.requiredServiceUuids,
                optionalServiceUuids = profile.optionalServiceUuids,
                required = required,
                name = profile.name,
                validate = { services -> profile.validate(this@Peripheral, services) },
                block = { state ->
                    profile.execute(this@Peripheral, state, this)
                }
            )
            return
        }
        profileImpl(
            scope = scope,
            requiredServiceUuids = profile.requiredServiceUuids,
            optionalServiceUuids = profile.optionalServiceUuids,
            required = required,
            name = profile.name,
            validate = null,
            block = { state ->
                when (state) {
                    is ProfileServices.Found -> {
                        // Wait until the local services are available.
                        val local = localServicesOf(profile)
                        try {
                            profile.validate(this@Peripheral, state.services, local)
                        } catch (e: IllegalArgumentException) {
                            logger?.warn(Layer.GATT, e) { "${profile.name ?: "Profile"}: Validation failed" }
                            if (required) {
                                disconnect(ConnectionState.Disconnected.Reason.RequiredServiceNotFound)
                            }
                            profile.reportUnsupported(this@Peripheral)
                            return@profileImpl
                        }
                        profile.start(this@Peripheral, this)
                    }
                    is ProfileServices.Unsupported -> profile.reportUnsupported(this@Peripheral)
                    is ProfileServices.Failed -> profile.reportFailed(this@Peripheral, state.reason)
                }
            }
        )
    }

    /**
     * Waits until the local services needed by the profile are available.
     *
     * The services are the views of the local server for this peripheral.
     */
    private suspend fun localServicesOf(profile: Profile): List<LocalService> {
        val server = checkNotNull(serverProvider) {
            "${profile.name ?: "Profile"} needs local services, but the peripheral has no central manager"
        }
        return server().services(identifier)
            .first { list -> profile.localServiceUuids.all { uuid -> list.any { it.uuid == uuid } } }
            .filter { it.uuid in profile.localServiceUuids }
    }

    @IgnorableReturnValue
    suspend fun awaitDisconnection(): ConnectionState.Disconnected.Reason? = state
        .filterIsInstance<ConnectionState.Disconnected>()
        .first().reason

    /**
     * The maximum amount of data, in bytes, that can be sent to a characteristic in a single write
     * operation.
     *
     * Maximum value length depends on [WriteType] and is calculated as:
     * * *512 bytes* for [WriteType.WITH_RESPONSE],
     * * *ATT MTU - 3 bytes* for [WriteType.WITHOUT_RESPONSE],
     * * *ATT MTU - 15 bytes* for [WriteType.SIGNED] (additional 12 bytes for the signature).
     *
     * @throws PeripheralNotConnectedException if the peripheral is not connected.
     * @throws SecurityException If BLUETOOTH_CONNECT permission is denied.
     */
    abstract fun maximumWriteValueLength(type: WriteType): Int

    /**
     * Reads the received signal strength indicator (RSSI) of the peripheral.
     *
     * Usually, the RSSI value is between -120 dBm (vary far) and -30 dBm (very close),
     * but the exact value depends on the TX power, antenna, environment, and other factors.
     *
     * @return The RSSI value in dBm.
     * @throws PeripheralNotConnectedException if the peripheral is not connected.
     * @throws OperationFailedException If reading RSSI could not be initiated.
     * @throws SecurityException If BLUETOOTH_CONNECT permission is denied.
     */
    suspend fun readRssi(): Int = withCallSite("readRssi") {
        impl.operationMutex.withLock {
            impl.events
                .onSubscription {
                    logger?.trace(Layer.LINK) { "Reading RSSI" }
                    try {
                        if (!isConnected || !impl.readRssi()) {
                            throw PeripheralNotConnectedException()
                        }
                    } catch (e: Exception) {
                        logger?.error(Layer.LINK) { "Reading RSSI failed: ${e.message}" }
                        throw e
                    }
                }
                .takeWhile { !it.isDisconnectionEvent }
                .filterIsInstance<RssiRead>()
                // TODO add .timeout(...)?
                .firstOrNull()?.rssi
                ?.also { logger?.info(Layer.LINK) { "RSSI read: $it dBm" } }
                ?: throw PeripheralNotConnectedException()
        }
    }

    /**
     * Disconnects the client from the peripheral.
     *
     * Note, that calling this method does not guarantee that the peripheral will disconnect;
     * other clients, also in other applications, may still be connected to the peripheral.
     *
     * This method does nothing if the peripheral is already disconnected.
     *
     * Runs in [NonCancellable] coroutine context.
     *
     * Hint: Use [CentralManager.connect] to connect to the peripheral.
     *
     * @throws SecurityException If BLUETOOTH_CONNECT permission is denied.
     */
    suspend fun disconnect() = disconnect(ConnectionState.Disconnected.Reason.Success)

    /**
     * Disconnects the client from the peripheral returning the given parameter as disconnection
     * reason.
     *
     * This method does nothing if the peripheral is already disconnected.
     *
     * Runs in [NonCancellable] coroutine context.
     *
     * @param reason The reason for disconnection. Use [Success][ConnectionState.Disconnected.Reason.Success]
     * when disconnection was initiated by the user.
     */
    internal suspend fun disconnect(reason: ConnectionState.Disconnected.Reason) = withCallSite("disconnect") {
        withContext(NonCancellable) {
            // Depending on the state...
            when (state.value) {
                is ConnectionState.Disconnected -> {
                    // Make sure auto-connection is closed.
                    close()
                    return@withContext
                }

                is ConnectionState.Disconnecting -> {
                    // Skip..
                }

                is ConnectionState.Connecting -> {
                    // Cancel the connection attempt.
                    logger?.trace(Layer.GAP) { "Cancelling connection to ${this@Peripheral}" }
                    state.update { ConnectionState.Disconnecting }
                }

                is ConnectionState.Connected -> {
                    // Disconnect from the peripheral.
                    logger?.trace(Layer.GAP) { "Disconnecting from ${this@Peripheral}" }
                    state.update { ConnectionState.Disconnecting }
                }
            }

            // Disconnect and wait until it is disconnected, then close.
            try {
                if (!impl.isClosed) {
                    await(
                        action = { impl.disconnect(reason) },
                        condition = { it.isDisconnected },
                        timeout = 500.milliseconds
                    )
                }
            } catch (e: TimeoutCancellationException) {
                if (!isDisconnected) {
                    logger?.warn(Layer.GAP) { "Disconnection takes longer than expected, closing" }
                }
            } finally {
                close()
                // If before calling disconnect() the state was not Connected (i.e. Connecting),
                // the state at this point will be Disconnecting. Change it to Disconnected manually.
                val disconnected = ConnectionState.Disconnected(reason)
                if (state.compareAndSet(expect = ConnectionState.Disconnecting, update = disconnected)) {
                    // The GATT event collector, which reports disconnections, is already cancelled.
                    disconnections.tryEmit(disconnected)
                }
            }
        }
    }

    // Other

    override fun toString(): String {
        return name ?: identifier.toString()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Peripheral<*, *>) return false

        return identifier == other.identifier
    }

    override fun hashCode(): Int {
        return identifier.hashCode()
    }
}