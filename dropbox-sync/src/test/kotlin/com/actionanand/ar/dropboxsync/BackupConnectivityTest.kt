package com.actionanand.ar.dropboxsync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class BackupConnectivityTest {
    @Test fun aNetworkWithoutValidatedInternetNeverQualifies() {
        for (policy in BackupNetwork.entries) {
            assertFalse(BackupConnectivity(validated = false, metered = true, wifi = true).allows(policy))
        }
    }

    @Test fun defaultHandoffIgnoresObsoleteCallbacksAndUnblocksWithoutActivityRestart() {
        val wifi = BackupConnectivity(true, false, true)
        val mobile = BackupConnectivity(true, true, false)
        val state = DefaultBackupNetwork("wifi", wifi)
        assertEquals(wifi, state.current)
        assertFalse(state.blocked("wifi", true).allows(BackupNetwork.CONNECTED))
        assertFalse(state.changed("wifi", wifi).allows(BackupNetwork.WIFI))
        assertEquals(wifi, state.blocked("wifi", false))
        assertFalse(state.available("mobile").validated)
        assertEquals(mobile, state.changed("mobile", mobile))
        assertEquals(mobile, state.lost("wifi"))
        assertEquals(mobile, state.blocked("wifi", true))
        assertEquals(mobile, state.changed("wifi", wifi))
        assertFalse(state.lost("mobile").validated)
        assertFalse(state.changed("mobile", mobile).validated)
        state.available("wifi")
        assertEquals(wifi, state.changed("wifi", wifi))
    }

    @Test fun meteringAndWifiAreIndependentAcrossNetworkChanges() {
        val meteredWifi = BackupConnectivity(validated = true, metered = true, wifi = true)
        val unmeteredWifi = meteredWifi.copy(metered = false)
        val cellular = meteredWifi.copy(wifi = false)
        fun eligible(network: BackupConnectivity) = BackupNetwork.entries.filter(network::allows).toSet()

        assertEquals(setOf(BackupNetwork.CONNECTED, BackupNetwork.METERED, BackupNetwork.WIFI), eligible(meteredWifi))
        assertEquals(setOf(BackupNetwork.CONNECTED, BackupNetwork.UNMETERED, BackupNetwork.WIFI), eligible(unmeteredWifi))
        assertEquals(setOf(BackupNetwork.CONNECTED, BackupNetwork.METERED), eligible(cellular))
        assertEquals(listOf("CONNECTED", "UNMETERED", "WIFI", "METERED"), BackupNetwork.entries.map { it.name })
    }
}
