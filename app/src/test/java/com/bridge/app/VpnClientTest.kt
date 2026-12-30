package com.bridge.app

import com.openrad.mobile.engine.EngineState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnClientTest {
    @Test fun previousSettingsDefaultToHapp() {
        assertEquals(VpnClient.HAPP, VpnClient.fromPackage(null))
        assertEquals(VpnClient.HAPP, VpnClient.fromPackage("other.app"))
    }

    @Test fun exactPackagesRoundTrip() {
        val clients = mapOf(
            "com.happproxy" to VpnClient.HAPP,
            "llc.itdev.incy" to VpnClient.INCY,
            "com.v2raytun.android" to VpnClient.V2RAYTUN,
            "com.mantaray.vpn" to VpnClient.MANTARAY,
        )
        assertEquals(clients, VpnClient.entries.associateBy { it.packageId })
        clients.forEach { (id, value) -> assertEquals(value, VpnClient.fromPackage(id)) }
    }

    @Test fun installedClientAloneIsNotAVpn() {
        for (client in VpnClient.entries) {
            val state = UiState(client = client, installed = setOf(client), mesh = Mesh.NONE)
            assertFalse(state.connected)
            assertTrue(state.copy(vpnUp = true).connected)
            assertFalse(state.copy(requireVpn = false).connected)
        }
    }

    @Test fun waitingCanBeCancelledAndAnExistingVpnCanBeManaged() {
        val waiting = UiState(mesh = Mesh.NONE, waitingForVpn = true, running = true)
        assertEquals("Отменить", waiting.buttonText)
        val active = waiting.copy(waitingForVpn = false, vpnUp = true, running = false)
        assertEquals("Настройки VPN", active.buttonText)
    }

    @Test fun vpnLossDoesNotHideTheStopButton() {
        val active = listOf(
            UiState(ts = TsState(state = "Running")),
            UiState(mesh = Mesh.ZEROTIER, zt = ZtState(running = true, ready = true, ip = "10.0.0.2")),
            UiState(mesh = Mesh.RADMIN, rad = RadState(running = true, ready = true,
                engine = EngineState(phase = EngineState.Phase.ONLINE))),
        )
        for (s in active) {
            assertTrue(s.copy(vpnUp = true).connected)
            assertFalse(s.connected)
            assertTrue(s.canDisconnect)
            assertTrue(s.copy(requireVpn = false).connected)
        }
    }
}
