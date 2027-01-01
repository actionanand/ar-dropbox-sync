package com.actionanand.ar.dropboxsync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    @Test fun roamingBetweenDefaultsCannotClearTheCurrentNetworksBlockOrMetering() {
        val wifi = BackupConnectivity(validated = true, metered = false, wifi = true)
        val mobile = BackupConnectivity(validated = true, metered = true, wifi = false)
        val network = DefaultBackupNetwork("home", wifi)

        network.available("mobile")
        network.blocked("mobile", true)
        network.changed("mobile", mobile)
        network.blocked("home", false)
        network.changed("home", wifi)
        network.available("mobile")
        assertFalse(network.current.allows(BackupNetwork.METERED))
        assertTrue(network.blocked("mobile", false).allows(BackupNetwork.METERED))
        assertFalse(network.current.allows(BackupNetwork.UNMETERED))

        assertFalse(network.available("office").allows(BackupNetwork.WIFI))
        network.blocked("mobile", true)
        network.changed("mobile", mobile)
        assertTrue(network.changed("office", wifi).allows(BackupNetwork.UNMETERED))
        assertTrue(network.current.allows(BackupNetwork.WIFI))
        assertFalse(network.current.allows(BackupNetwork.METERED))
    }

    @Test fun validatedCapabilitiesDoNotQualifyBeforeTheInitialBlockCallbackOnApi29AndNewer() {
        val wifi = BackupConnectivity(true, false, true)
        val mobile = BackupConnectivity(true, true, false)
        val network = DefaultBackupNetwork<String>(null, DefaultBackupNetwork.OFFLINE, reportsBlockedStatus = true)
        network.available("wifi")
        assertFalse(network.changed("wifi", wifi).allows(BackupNetwork.WIFI))
        assertFalse(network.blocked("wifi", true).allows(BackupNetwork.CONNECTED))
        assertTrue(network.blocked("wifi", false).allows(BackupNetwork.WIFI))

        network.available("mobile")
        assertFalse(network.changed("mobile", mobile).allows(BackupNetwork.METERED))
        assertFalse(network.blocked("wifi", false).allows(BackupNetwork.CONNECTED))
        assertTrue(network.blocked("mobile", false).allows(BackupNetwork.METERED))
        assertFalse(network.blocked("mobile", true).allows(BackupNetwork.CONNECTED))
        assertFalse(network.changed("mobile", mobile.copy(validated = false)).allows(BackupNetwork.METERED))
        assertFalse(network.blocked("mobile", false).allows(BackupNetwork.CONNECTED))
    }
}
