package com.actionanand.ar.dropboxsync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Capabilities of the app's current default network. Transport and billing are independent. */
data class BackupConnectivity(val validated: Boolean, val metered: Boolean, val wifi: Boolean) {
    fun allows(policy: BackupNetwork): Boolean = validated && when (policy) {
        BackupNetwork.CONNECTED -> true
        BackupNetwork.UNMETERED -> !metered
        BackupNetwork.WIFI -> wifi
        BackupNetwork.METERED -> metered
    }
}

// Callback events are ordered by Android. Keep network identity and policy state together
// so a delayed loss/block event from an old default cannot invalidate a new one.
internal class DefaultBackupNetwork<N : Any>(
    initial: N?, capabilities: BackupConnectivity, private val reportsBlockedStatus: Boolean = false,
) {
    private var network = initial
    private var capabilities = capabilities
    private var blocked = initialBlockedStatus()
    val current: BackupConnectivity get() = if (blocked == false) capabilities else capabilities.copy(validated = false)

    private fun initialBlockedStatus(): Boolean? = if (reportsBlockedStatus) null else false

    fun available(next: N): BackupConnectivity {
        if (network != next) {
            network = next
            capabilities = OFFLINE
            blocked = initialBlockedStatus()
        }
        return current
    }

    fun changed(source: N, next: BackupConnectivity): BackupConnectivity {
        if (source == network) capabilities = next
        return current
    }

    fun blocked(source: N, value: Boolean): BackupConnectivity {
        if (source == network) blocked = value
        return current
    }

    fun lost(source: N): BackupConnectivity {
        if (source == network) {
            network = null
            capabilities = OFFLINE
            blocked = initialBlockedStatus()
        }
        return current
    }

    companion object {
        val OFFLINE = BackupConnectivity(validated = false, metered = false, wifi = false)
    }
}

internal class BackupConnectivityMonitor private constructor(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    // Fail closed until the ordered initial callback arrives. A synchronous
    // bootstrap snapshot can become obsolete before registration if the network
    // disappears and no initial onAvailable is delivered.
    private val network = DefaultBackupNetwork<Network>(null, DefaultBackupNetwork.OFFLINE,
        reportsBlockedStatus = Build.VERSION.SDK_INT >= 29)
    private val mutable = MutableStateFlow(network.current)
    val state = mutable.asStateFlow()

    init {
        manager?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(next: Network) { mutable.value = network.available(next) }
            override fun onCapabilitiesChanged(next: Network, capabilities: NetworkCapabilities) {
                mutable.value = network.changed(next, this@BackupConnectivityMonitor.capabilities(capabilities))
            }
            override fun onBlockedStatusChanged(next: Network, blocked: Boolean) {
                mutable.value = network.blocked(next, blocked)
            }
            override fun onLost(next: Network) { mutable.value = network.lost(next) }
        })
    }

    // All consumers, including the transfer engine, use the same authoritative
    // callback state; synchronous queries inside callbacks can return stale data.
    fun current(): BackupConnectivity = state.value

    private fun capabilities(value: NetworkCapabilities?): BackupConnectivity = BackupConnectivity(
        validated = value?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } == true,
        metered = value?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false,
        wifi = value?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
    )

    companion object {
        private var instance: BackupConnectivityMonitor? = null

        @Synchronized
        fun get(context: Context): BackupConnectivityMonitor = instance ?: BackupConnectivityMonitor(context.applicationContext)
            .also { instance = it }
    }
}
