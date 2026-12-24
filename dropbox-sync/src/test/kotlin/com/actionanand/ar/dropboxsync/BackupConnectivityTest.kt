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
