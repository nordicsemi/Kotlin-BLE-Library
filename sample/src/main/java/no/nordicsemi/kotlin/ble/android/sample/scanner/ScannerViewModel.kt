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

package no.nordicsemi.kotlin.ble.android.sample.scanner

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onEmpty
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.nordicsemi.kotlin.ble.android.sample.common.AttributeAction
import no.nordicsemi.kotlin.ble.android.sample.common.AttributeValue
import no.nordicsemi.kotlin.ble.android.sample.common.RssiMonitor
import no.nordicsemi.kotlin.ble.android.sample.common.Timestamped
import no.nordicsemi.kotlin.ble.android.sample.scanner.profile.LedButtonProfile
import no.nordicsemi.kotlin.ble.android.sample.scanner.profile.impl.LedButtonServiceImpl
import no.nordicsemi.kotlin.ble.client.AnyRemoteService
import no.nordicsemi.kotlin.ble.client.ProfileServices
import no.nordicsemi.kotlin.ble.client.RemoteCharacteristic
import no.nordicsemi.kotlin.ble.client.RemoteDescriptor
import no.nordicsemi.kotlin.ble.client.RemoteServices
import no.nordicsemi.kotlin.ble.client.android.CentralManager
import no.nordicsemi.kotlin.ble.client.android.ConnectionPriority
import no.nordicsemi.kotlin.ble.client.android.Peripheral
import no.nordicsemi.kotlin.ble.client.android.ScanResult
import no.nordicsemi.kotlin.ble.client.android.preview.PreviewPeripheral
import no.nordicsemi.kotlin.ble.client.android.preview.PreviewScanResult
import no.nordicsemi.kotlin.ble.client.distinctByPeripheral
import no.nordicsemi.kotlin.ble.core.CharacteristicProperty
import no.nordicsemi.kotlin.ble.core.ConnectionState
import no.nordicsemi.kotlin.ble.core.Phy
import no.nordicsemi.kotlin.ble.core.PhyInUse
import no.nordicsemi.kotlin.ble.core.WriteType
import timber.log.Timber
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@HiltViewModel
class ScannerViewModel @Inject constructor(
    private val centralManager: CentralManager,
    // We're not using ViewModelScope. For test purposes it's better to create a custom Scope,
    // also connected to the ViewModel lifecycle, but which can be replaced in tests.
    private val scope: CoroutineScope,
): ViewModel() {
    val state = centralManager.state

    // This must be initialized before the peripherals below, as their state observers use it
    // as soon as they receive the first state.
    private val connectionScopeMap = mutableMapOf<Peripheral, CoroutineScope>()

    val peripherals: StateFlow<List<ScanResult>>
        field = MutableStateFlow<List<ScanResult>>(
            listOf(
                // Note: It's not possible to connect to PreviewPeripheral instances.
                //       An exception is thrown, that it was obtained using a different CentralManager.
                // TODO Allow it?
                PreviewScanResult(
                    peripheral = PreviewPeripheral(scope, phy = PhyInUse(txPhy = Phy.PHY_LE_1M, rxPhy = Phy.PHY_LE_2M))
                        .apply {
                            // Track state of each peripheral.
                            // Note, that the states are observed using the view model scope, even when the
                            // device isn't connected.
                            observePeripheralState(this, scope)
                            // Track bond state of each peripheral.
                            observeBondState(this, scope)
                        },
                    isConnectable = true,
                )
            )
        )

    val isScanning: StateFlow<Boolean>
        field = MutableStateFlow(false)

    /**
     * The last values of characteristics and descriptors, keyed by the attribute instance.
     */
    val attributeValues: StateFlow<Map<Any, AttributeValue>>
        field = MutableStateFlow<Map<Any, AttributeValue>>(emptyMap())

    /**
     * Subscriptions to notifications or indications started from the UI.
     *
     * Access only using [startSubscription], [stopSubscription] and [onSubscriptionCompleted],
     * which synchronize on the map. `ConcurrentHashMap.computeIfAbsent` would be simpler,
     * but it requires API 24.
     */
    private val subscriptions = mutableMapOf<RemoteCharacteristic, Job>()

    private val rssiMonitors = mutableMapOf<Peripheral, RssiMonitor>()

    private var scanningJob: Job? = null

    fun onScanRequested() {
        scanningJob = centralManager
            .scan(5000.milliseconds) {
//                Any {
//                    ManufacturerData(0x0059)
//                    ServiceUuid(Uuid.fromShortUuid(0x1809))
//                }
//                ServiceUuid(Uuid.parse("00001523-1212-EFDE-1523-785FEABCD123"))
//                Any {
//                    Name("Pixel 5")
//                    Name("Pixel 7")
//                    Name("DFU1A06")
//                    Name("HR Sensor")
//                    Name("Zephyr")
//                    Name(Regex("Mesh.*"))
//                    Name(Regex("Nordic.*"))
//                    Name(Regex("nRF.*"))
//                }
            }
            .onStart {
                isScanning.update { true }
            }
            .filter { result ->
                result.isConnectable != false && result.advertisingData.name != null
            }
            .distinctByPeripheral()
            .filterNot { result ->
                peripherals.value.any { it.peripheral == result.peripheral }
            }
            //.distinct()
            .onEach { result ->
                val newPeripheral = result.peripheral
                Timber.i("Found new device: ${newPeripheral.name} (${newPeripheral.address}), connectable: ${result.isConnectable}")
                peripherals.update { peripherals.value + result }
            }
            .map { it.peripheral }
            .onEach { peripheral ->
                // Track state of each peripheral.
                // Note, that the states are observed using the view model scope, even when the
                // device isn't connected.
                observePeripheralState(peripheral, scope)
                // Track bond state of each peripheral.
                observeBondState(peripheral, scope)
            }
            .catch { t ->
                Timber.e("Scan failed: $t")
            }
            .onCompletion {
                isScanning.update { false }
            }
            .launchIn(scope)
    }

    fun onStopScanRequested() {
        scanningJob?.cancel()
    }

    fun onPeripheralSelected(peripheral: Peripheral) {
        // If the connection scope exists for the given peripheral, that means we're connected
        // and the user initiated disconnection.
        val connectionScope = connectionScopeMap[peripheral]
        connectionScope?.launch {
            Timber.v("Disconnecting from ${peripheral.name}...")
            try {
                peripheral.disconnect()
                Timber.i("Disconnected from ${peripheral.name}!")
            } catch (e: Exception) {
                Timber.e(e, "Disconnect failed")
            }
        } ?: run {
            // Otherwise, create a new connection scope that will handle all events until we are
            // done with the device.
            connectionScopeMap[peripheral] = CoroutineScope(context = Dispatchers.IO)
                .apply {
                    val connectionScope = this
                    launch {
                        try {
                            // This could be wrapped in withTimeout, but the Direct option
                            // already specifies a timeout.
                            connect(peripheral, true)

                            // The first time the app connects to the peripheral it needs to initiate
                            // observers for various parameters.
                            // The observers will get canceled when the connection scope gets canceled,
                            // that is when the device is manually disconnected in case of auto connect,
                            // or disconnects for any reason when auto connect was false.
                            observeMtu(peripheral, this)
                            observePhy(peripheral, this)
                            observeConnectionParameters(peripheral, this)
                            pollRssi(peripheral, this)
                            observeServices(peripheral, this)

                            installLbsProfile(peripheral, required = false) { state ->
                                // When the Button is long-clicked, cancel the profile scope.
                                // This will disconnect the device.
                                state.buttonLongPressed
                                    .onEach {
                                        Timber.w("LBS: Long button press detected, closing profile")
                                        this@installLbsProfile.cancel()
                                    }
                                    .launchIn(this)

                                // Tapping Button starts and stops blinking LED.
                                Timber.v("LBS: Click Button to toggle LED blinking, Long Click to disconnect")
                                while (isActive) {
                                    state.buttonPressed.firstOrNull() ?: break

                                    // Blink until the button is pressed again.
                                    val blinking = launch {
                                        while (isActive) {
                                            // We use NonCancellable to make sure the LED doesn't
                                            // quick-blink when turned off.
                                            withContext(NonCancellable) {
                                                state.led.value = true
                                                delay(250.milliseconds)
                                                state.led.value = false
                                                delay(250.milliseconds)
                                            }
                                        }
                                    }
                                    state.buttonPressed.firstOrNull()
                                    blinking.cancel()
                                }
                                // There's no need to await cancellation, as the loop ends only
                                // on cancellation.
                                // awaitCancellation()
                            }
                        } catch (e: Exception) {
                            Timber.e(e, "Connection attempt failed")
                            cancelConnectionScope(peripheral, connectionScope)
                        }
                    }
                }
        }
    }

    fun onBondRequested(peripheral: Peripheral) {
        scope.launch {
            try {
                Timber.i("Bonding with ${peripheral.name}...")
                peripheral.createBond()
                Timber.i("Bonding successful")
            } catch (e: Exception) {
                Timber.e(e, "Bonding failed")
            }
        }
    }

    fun onRemoveBondRequested(peripheral: Peripheral) {
        scope.launch {
            try {
                Timber.i("Removing bond information...")
                peripheral.removeBond()
                Timber.i("Bond removed")
            } catch (e: Exception) {
                Timber.e(e, "Removing bond failed")
            }
        }
    }

    fun onClearCacheRequested(peripheral: Peripheral) {
        scope.launch {
            try {
                Timber.i("Clearing cache...")
                peripheral.refreshCache()
                Timber.i("Cache cleared")
            } catch (e: Exception) {
                Timber.e(e, "Clearing cache failed")
            }
        }
    }

    /** Returns the monitor with RSSI of the given peripheral. It is updated while connected. */
    fun rssiMonitor(peripheral: Peripheral): RssiMonitor = synchronized(rssiMonitors) {
        rssiMonitors.getOrPut(peripheral) { RssiMonitor() }
    }

    fun onRequestConnectionPriority(peripheral: Peripheral, priority: ConnectionPriority) {
        scope.launch {
            try {
                peripheral.requestConnectionPriority(priority)
            } catch (e: Exception) {
                Timber.e(e, "Requesting connection priority failed")
            }
        }
    }

    fun onAttributeAction(action: AttributeAction) {
        when (action) {
            is AttributeAction.Read -> read(action.characteristic)
            is AttributeAction.Write -> write(action.characteristic, action.value, action.writeType)
            is AttributeAction.ToggleNotifications -> toggleNotifications(action.characteristic)
            is AttributeAction.ReadDescriptor -> read(action.descriptor)
        }
    }

    override fun onCleared() {
        super.onCleared()
        centralManager.close()
    }

    // ---- Implementation ----

    private suspend fun connect(peripheral: Peripheral, autoConnect: Boolean) {
        Timber.v("Connecting to ${peripheral.name}...")
        centralManager.connect(
            peripheral = peripheral,
            options = if (autoConnect) {
                CentralManager.ConnectionOptions.AutoConnect()
            } else {
                CentralManager.ConnectionOptions.Direct(
                    timeout = 3.seconds,
                    retry = 2,
                    retryDelay = 1.seconds,
                    automaticallyRequestHighestValueLength = true,
                )
            },
        )
        Timber.i("Connected to ${peripheral.name}!")
    }

    private suspend fun initiateConnection(peripheral: Peripheral) {
        try {
            // MTU request is done automatically on connection.
            // peripheral.requestHighestValueLength()

            // Check maximum write length
            val writeType = WriteType.WITHOUT_RESPONSE
            val length = peripheral.maximumWriteValueLength(writeType)
            Timber.i("Maximum write length for $writeType: $length bytes")

            // Read PHY
            Timber.i("PHY in use: ${peripheral.phy.value}")

            // Request connection priority
            val newConnectionParameters = peripheral.requestConnectionPriority(ConnectionPriority.HIGH)
            Timber.i("Connection priority changed to HIGH")
            Timber.i("New connection parameters: $newConnectionParameters")
        } catch (e: Exception) {
            Timber.e("Peripheral disconnected before initialization completed: ${e.message}")
        }
    }

    /**
     * Reads RSSI every [interval] while the peripheral is connected.
     *
     * RSSI is not reported by the system, it has to be polled.
     */
    private fun pollRssi(peripheral: Peripheral, scope: CoroutineScope, interval: Duration = 2.seconds) {
        val monitor = rssiMonitor(peripheral)
        peripheral.state
            .map { it.isConnected }
            .distinctUntilChanged()
            .mapLatest { isConnected ->
                if (!isConnected) {
                    monitor.clear()
                    return@mapLatest
                }
                while (true) {
                    try {
                        monitor.add(peripheral.readRssi())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w("Reading RSSI failed: ${e.message}")
                    }
                    delay(interval)
                }
            }
            .launchIn(scope)
    }

    private fun observeMtu(peripheral: Peripheral, scope: CoroutineScope) {
        peripheral.mtu
            .onEach {
                Timber.i("MTU changed to: $it")
            }
            .onEmpty {
                Timber.w("MTU didn't change")
            }
            .onCompletion {
                Timber.d("MTU collection completed")
            }
            .launchIn(scope)
    }

    private fun observePhy(peripheral: Peripheral, scope: CoroutineScope) {
        peripheral.phy
            .onEach {
                Timber.i("PHY changed to: $it")
            }
            .onEmpty {
                Timber.w("PHY didn't change")
            }
            .onCompletion {
                Timber.d("PHY collection completed")
            }
            .launchIn(scope)
    }

    private fun observeConnectionParameters(peripheral: Peripheral, scope: CoroutineScope) {
        peripheral.connectionParameters
            .onEach {
                Timber.i("Connection parameters changed to: $it")
            }
            .onEmpty {
                Timber.w("Connection parameters didn't change")
            }
            .onCompletion {
                Timber.d("Connection parameters collection completed")
            }
            .launchIn(scope)
    }

    private fun observeServices(peripheral: Peripheral, scope: CoroutineScope) {
        // Services will change multiple times. Initially, the services() will emit Unknown (event 1),
        // followed by Discovering (event 2).
        // When services are discovered, it will emit Discovered with the list of services (event 3).
        // If the services change later, it will emit Unknown again (event 4), followed by
        // Discovering and Discovered with the new list.
        // The event index is printed to be able to track which services does this apply to.
        var event = 0

        peripheral.services()
            .onEach { services ->
                // On each services change, increment the event index.
                event += 1
                Timber.i("($event) Services changed: $services")
            }
            .onEach {
                // Forget values of invalidated attributes.
                attributeValues.update { values ->
                    values.filterKeys { attribute ->
                        when (attribute) {
                            is RemoteCharacteristic -> attribute.owner != null
                            is RemoteDescriptor -> attribute.owner != null
                            else -> false
                        }
                    }
                }
            }
            .mapNotNull { (it as? RemoteServices.Discovered)?.services }
            .onEach { services ->
                // Keep the current event fixed in this block.
                val ce = event

                // Values are not read and notifications are not enabled automatically.
                // Use R, W, N and I buttons in the UI instead.
                services.allCharacteristics().forEach { remoteCharacteristic ->
                    // Observe notifications or indications state.
                    if (remoteCharacteristic.isSubscribable()) {
                        observeNotificationState(remoteCharacteristic, ce, scope)
                    }
                }
            }
            // This catch would cancel the flow and stop collecting.
            // Instead, exceptions are caught in onEach above.
            .catch { t->
                Timber.wtf(t, "Operation failed: ${t.message}")
            }
            .onCompletion {
                Timber.d("Service collection completed")
            }
            .launchIn(scope)
    }

    private fun read(characteristic: RemoteCharacteristic) {
        launchOperation(characteristic, "Reading ${characteristic.uuid}") {
            val value = characteristic.read()
            Timber.i("Value of ${characteristic.uuid}: 0x${value.toHexString()}")
            updateValue(characteristic) {
                copy(received = Timestamped(value), notificationCount = 0, error = null)
            }
        }
    }

    private fun write(characteristic: RemoteCharacteristic, value: ByteArray, writeType: WriteType) {
        launchOperation(characteristic, "Writing to ${characteristic.uuid}") {
            characteristic.write(value, writeType)
            Timber.i("Wrote 0x${value.toHexString()} to ${characteristic.uuid} using $writeType")
            updateValue(characteristic) { copy(sent = Timestamped(value), error = null) }
        }
    }

    private fun read(descriptor: RemoteDescriptor) {
        launchOperation(descriptor, "Reading descriptor ${descriptor.uuid}") {
            val value = descriptor.read()
            Timber.i("Value of descriptor ${descriptor.uuid}: 0x${value.toHexString()}")
            updateValue(descriptor) { copy(received = Timestamped(value), error = null) }
        }
    }

    private fun toggleNotifications(characteristic: RemoteCharacteristic) {
        // If the notifications are enabled, or are being enabled, disable them.
        // Mind, that they could have been enabled elsewhere, e.g. by the LBS profile.
        val job = stopSubscription(characteristic)
        if (characteristic.isNotifying.value || job != null) {
            launchOperation(characteristic, "Disabling notifications on ${characteristic.uuid}") {
                // Cancelling the subscription stops collecting values, but does not
                // disable notifications on the peripheral. This has to be done manually.
                job?.cancelAndJoin()
                if (characteristic.isNotifying.value) {
                    characteristic.setNotifying(false)
                }
                updateValue(characteristic) { copy(error = null) }
            }
            return
        }

        // subscribe() enables notifications or indications when the Flow starts being collected.
        startSubscription(characteristic)
    }

    /**
     * Starts collecting values of the given characteristic, unless already collecting.
     */
    private fun startSubscription(characteristic: RemoteCharacteristic) {
        synchronized(subscriptions) {
            // The job is added while holding the lock, so it can't complete before it's added.
            if (characteristic !in subscriptions) {
                subscriptions[characteristic] = collectValues(characteristic)
            }
        }
    }

    /**
     * Removes the subscription of the given characteristic.
     *
     * @return The job collecting the values, or `null` if there was none. It is not cancelled.
     */
    private fun stopSubscription(characteristic: RemoteCharacteristic): Job? =
        synchronized(subscriptions) {
            subscriptions.remove(characteristic)
        }

    /**
     * Removes the subscription of the given characteristic, if it is still the given job.
     *
     * A newer subscription is not removed, if the user toggled notifications quickly.
     */
    private fun onSubscriptionCompleted(characteristic: RemoteCharacteristic, job: Job) {
        synchronized(subscriptions) {
            if (subscriptions[characteristic] === job) {
                subscriptions.remove(characteristic)
            }
        }
    }

    /**
     * Observes the state of notifications or indications of the given characteristic.
     *
     * Notifications may be enabled from the UI, or elsewhere, e.g. by the LBS profile.
     * Whenever they get enabled, the values are collected, so that they can be shown in the UI.
     * When they get disabled, collection is stopped.
     */
    /**
     * Returns all characteristics of the services, including those in included services.
     */
    private fun List<AnyRemoteService>.allCharacteristics(): List<RemoteCharacteristic> =
        flatMap { service ->
            service.characteristics + service.includedServices.allCharacteristics()
        }.distinct()

    private fun observeNotificationState(
        characteristic: RemoteCharacteristic,
        event: Int,
        scope: CoroutineScope,
    ) {
        characteristic.isNotifying
            .withIndex()
            .onEach { (index, isNotifying) ->
                // Skip the initial value, unless the notifications were already enabled.
                if (index == 0 && !isNotifying) return@onEach
                Timber.i("($event) Notifications for ${characteristic.uuid} are now ${if (isNotifying) "enabled" else "disabled"}")

                // The state is also reset when the characteristic gets invalidated.
                if (characteristic.owner == null) return@onEach

                // isNotifying changes right after the CCCD was written.
                recordCccdWrite(characteristic, isNotifying)

                if (isNotifying) {
                    // If the notifications were enabled elsewhere, start collecting values.
                    // They are already enabled, so subscribe() won't write the CCCD again.
                    // Mind, that values received before the collection starts are missed.
                    startSubscription(characteristic)
                } else {
                    // If the notifications were disabled elsewhere, stop collecting values.
                    stopSubscription(characteristic)?.cancel()
                }
            }
            .launchIn(scope)
    }

    /**
     * Subscribes to value changes of the given characteristic and records received values.
     *
     * @return The job collecting the values.
     */
    private fun collectValues(characteristic: RemoteCharacteristic): Job =
        flow {
            // subscribe() throws immediately if the characteristic is invalid or not subscribable.
            // Wrapping it in a flow allows to handle all errors in catch below.
            emitAll(
                characteristic.subscribe {
                    // This is called when the notifications are enabled.
                    Timber.i("Subscribed to $uuid")
                    updateValue(this) { copy(notificationCount = 0, error = null) }
                }
            )
        }
        .onEach { value ->
            // This is called when a notification or indication is received.
            Timber.i("Value of ${characteristic.uuid} changed: 0x${value.toHexString()}")
            updateValue(characteristic) {
                copy(received = Timestamped(value), notificationCount = notificationCount + 1)
            }
        }
        .catch { e ->
            // This is called when subscription fails.
            Timber.e(e, "Subscription to ${characteristic.uuid} failed: ${e.message}")
            updateValue(characteristic) { copy(error = Timestamped(e.describe())) }
        }
        .onCompletion {
            // This is called when notifications were disabled, or when the characteristic
            // becomes invalid, that is on disconnection or service change.
            Timber.d("Stopped observing updates from ${characteristic.uuid}")
            onSubscriptionCompleted(characteristic, currentCoroutineContext().job)
        }
        .launchIn(scope)

    /**
     * Records the value written to the Client Characteristic Configuration descriptor.
     *
     * The CCCD is written internally by the library, so the value is recreated here
     * the same way.
     */
    private fun recordCccdWrite(characteristic: RemoteCharacteristic, enabled: Boolean) {
        val cccd = characteristic.descriptors
            .firstOrNull { it.isClientCharacteristicConfiguration }
            ?: return
        val value = when {
            !enabled -> byteArrayOf(0x00, 0x00)
            // Notifications have priority over indications, if both are supported.
            CharacteristicProperty.NOTIFY in characteristic.properties -> byteArrayOf(0x01, 0x00)
            else -> byteArrayOf(0x02, 0x00)
        }
        updateValue(cccd) { copy(sent = Timestamped(value), error = null) }
    }

    /**
     * Launches a GATT operation and records an error, if it fails.
     */
    private fun launchOperation(attribute: Any, name: String, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "$name failed: ${e.message}")
                updateValue(attribute) { copy(error = Timestamped(e.describe())) }
            }
        }
    }

    private fun updateValue(attribute: Any, transform: AttributeValue.() -> AttributeValue) {
        attributeValues.update { values ->
            values + (attribute to (values[attribute] ?: AttributeValue()).transform())
        }
    }

    private fun Throwable.describe(): String = message ?: javaClass.simpleName

    private suspend fun installLbsProfile(
        peripheral: Peripheral,
        required: Boolean,
        block: suspend CoroutineScope.(LedButtonProfile.State) -> Unit,
    ) {
        peripheral.profile(
            serviceUuid = LedButtonProfile.SERVICE_UUID,
            required = required,
            name = "LBS",
        ) { result ->
            when (result) {
                is ProfileServices.Found -> {
                    val state = LedButtonServiceImpl(result.services, this)
                    Timber.i("LBS: LED Button Service found")
                    block(state)
                }
                is ProfileServices.Unsupported ->
                    Timber.i("LBS: LED Button Service not supported by this peripheral")
                is ProfileServices.Failed ->
                    Timber.w("LBS: Service discovery failed (reason: ${result.reason})")
            }
        }
    }

    /**
     * Cancels the given connection scope, and forgets it, unless it was already replaced
     * by the scope of a newer connection to the same peripheral.
     */
    private fun cancelConnectionScope(peripheral: Peripheral, connectionScope: CoroutineScope?) {
        if (connectionScope == null) return
        if (connectionScopeMap[peripheral] === connectionScope) {
            connectionScopeMap.remove(peripheral)
        }
        connectionScope.cancel()
    }

    private fun observePeripheralState(peripheral: Peripheral, scope: CoroutineScope) {
        peripheral.state
            .onEach {
                Timber.i("State of $peripheral: $it")

                // Each time a connection changes, handle the new state
                when (it) {
                    is ConnectionState.Connected -> {
                        connectionScopeMap[peripheral]?.launch {
                            initiateConnection(peripheral)
                        }
                    }

                    is ConnectionState.Disconnected -> {
                        // The scope of the connection that has just ended. A new connection
                        // started in the meantime has its own scope, which must not be cancelled.
                        val connectionScope = connectionScopeMap[peripheral]
                        scope.launch {
                            // Just for testing, wait with cancelling the scope to get all the logs.
                            delay(500.milliseconds)
                            // Cancel connection scope, so that previously launched jobs are canceled.
                            cancelConnectionScope(peripheral, connectionScope)
                        }
                    }

                    else -> { /* Ignore */ }
                }
            }
            .onCompletion {
                Timber.d("State collection for $peripheral completed")
            }
            .launchIn(scope)
    }

    private fun observeBondState(peripheral: Peripheral, scope: CoroutineScope) {
        peripheral.bondState
            .onEach {
                Timber.i("Bond state of $peripheral: $it")
            }
            .onCompletion {
                Timber.d("Bond state collection for $peripheral completed")
            }
            .launchIn(scope)
    }
}
