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

package no.nordicsemi.kotlin.ble.client.android.mock

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no.nordicsemi.kotlin.ble.client.android.CentralManager
import no.nordicsemi.kotlin.ble.client.android.CentralManager.ConnectionOptions
import no.nordicsemi.kotlin.ble.client.mock.AddressType
import no.nordicsemi.kotlin.ble.client.mock.PeripheralSpec
import no.nordicsemi.kotlin.ble.client.mock.Proximity
import no.nordicsemi.kotlin.ble.core.ConnectionState
import no.nordicsemi.kotlin.ble.core.ConnectionState.Disconnected.Reason
import no.nordicsemi.kotlin.ble.core.LegacyAdvertisingSetParameters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val ADDRESS = "CA:FE:00:00:00:02"

/**
 * With auto connect, a lost link is reported as Connected -> Connecting, without the Disconnected
 * state, so the reason of the disconnection is not available in `state`. The `disconnections`
 * flow reports every disconnection with its reason (issue #373).
 */
class DisconnectionReasonTest {

    private fun spec(proximity: Proximity = Proximity.IMMEDIATE) = PeripheralSpec.simulatePeripheral(
        identifier = ADDRESS,
        addressType = AddressType.PUBLIC,
        proximity = proximity,
    ) {
        connectable(name = "Device") {}
        advertising(
            parameters = LegacyAdvertisingSetParameters(connectable = true, interval = 100.milliseconds),
        ) {
            CompleteLocalName("Device")
        }
    }

    private fun TestScope.newManager(vararg specs: PeripheralSpec<String>) =
        CentralManager.mock(scope = backgroundScope).apply { simulatePeripherals(specs.toList()) }

    @Test
    fun `link loss with auto connect is reported with the reason although the state skips Disconnected`() = runTest {
        val spec = spec()
        val manager = newManager(spec)
        val peripheral = checkNotNull(manager.getPeripheralById(ADDRESS))
        manager.connect(peripheral, ConnectionOptions.AutoConnect())
        val states = mutableListOf<ConnectionState>()
        val disconnections = mutableListOf<ConnectionState.Disconnected>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { peripheral.state.collect { states += it } }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { peripheral.disconnections.collect { disconnections += it } }

        spec.simulateDisconnection()
        advanceTimeBy(1.seconds)
        runCurrent()

        // The state alone doesn't tell why the link was lost...
        assertFalse(states.any { it is ConnectionState.Disconnected }, "States: $states")
        // ...but the disconnections flow does.
        assertEquals(listOf(ConnectionState.Disconnected(Reason.TerminatePeerUser)), disconnections)
    }

    @Test
    fun `every link loss with auto connect is reported, also when the reason repeats`() = runTest {
        val spec = spec()
        val manager = newManager(spec)
        val peripheral = checkNotNull(manager.getPeripheralById(ADDRESS))
        manager.connect(peripheral, ConnectionOptions.AutoConnect())
        val disconnections = mutableListOf<ConnectionState.Disconnected>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { peripheral.disconnections.collect { disconnections += it } }

        repeat(2) {
            spec.simulateDisconnection()
            advanceTimeBy(30.seconds)
            runCurrent()
        }

        assertEquals(
            List(2) { ConnectionState.Disconnected(Reason.TerminatePeerUser) },
            disconnections,
        )
    }

    @Test
    fun `connect while the system is reconnecting waits for the reconnection`() = runTest {
        val spec = spec()
        val manager = newManager(spec)
        val peripheral = checkNotNull(manager.getPeripheralById(ADDRESS))
        manager.connect(peripheral, ConnectionOptions.AutoConnect())

        spec.simulateDisconnection()
        runCurrent()
        // The link was lost and the system is reconnecting, which the app can't tell from a new connection.
        assertEquals(ConnectionState.Connecting, peripheral.state.value)

        // Must not start another connection attempt, which used to crash with an AssertionError.
        manager.connect(peripheral, ConnectionOptions.AutoConnect())

        assertEquals(ConnectionState.Connected, peripheral.state.value)
    }

    @Test
    fun `concurrent connect calls start only one connection attempt`() = runTest {
        val manager = newManager(spec())
        val peripheral = checkNotNull(manager.getPeripheralById(ADDRESS))

        val first = async { manager.connect(peripheral, ConnectionOptions.AutoConnect()) }
        val second = async { manager.connect(peripheral, ConnectionOptions.AutoConnect()) }
        first.await()
        second.await()

        assertEquals(ConnectionState.Connected, peripheral.state.value)
    }

    @Test
    fun `disconnect requested by the app is reported with reason Success`() = runTest {
        val manager = newManager(spec())
        val peripheral = checkNotNull(manager.getPeripheralById(ADDRESS))
        manager.connect(peripheral, ConnectionOptions.AutoConnect())
        val disconnections = mutableListOf<ConnectionState.Disconnected>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { peripheral.disconnections.collect { disconnections += it } }

        val before = peripheral.state.value
        peripheral.disconnect()
        advanceTimeBy(1.seconds)
        runCurrent()

        assertEquals(
            listOf(ConnectionState.Disconnected(Reason.Success)),
            disconnections,
            "State before disconnect: $before, state now: ${peripheral.state.value}",
        )
        assertEquals(
            ConnectionState.Disconnected(Reason.Success),
            peripheral.state.value,
            "State before disconnect: $before, disconnections: $disconnections",
        )
    }

    @Test
    fun `disconnect while connecting is reported exactly once`() = runTest {
        val manager = newManager(spec(proximity = Proximity.OUT_OF_RANGE))
        val peripheral = checkNotNull(manager.getPeripheralById(ADDRESS))
        val disconnections = mutableListOf<ConnectionState.Disconnected>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { peripheral.disconnections.collect { disconnections += it } }
        val job = async { runCatching { manager.connect(peripheral, ConnectionOptions.AutoConnect()) } }
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(ConnectionState.Connecting, peripheral.state.value)

        peripheral.disconnect()
        advanceTimeBy(1.seconds)
        runCurrent()
        job.await()

        assertEquals(
            listOf(ConnectionState.Disconnected(Reason.Success)),
            disconnections,
            "State: ${peripheral.state.value}",
        )
    }
}
