package com.actionanand.ar.dropboxsync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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

internal class BackupConnectivityMonitor private constructor(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val mutable = MutableStateFlow(current())
    val state = mutable.asStateFlow()

    init {
        manager?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refresh()
            override fun onLost(network: Network) = refresh()
        })
        refresh()
    }

    fun current(): BackupConnectivity {
        val capabilities = manager?.activeNetwork?.let(manager::getNetworkCapabilities)
        return BackupConnectivity(
            validated = capabilities?.let {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } == true,
            metered = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false,
            wifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
        )
    }

    private fun refresh() { mutable.value = current() }

    companion object {
        private var instance: BackupConnectivityMonitor? = null

        @Synchronized
        fun get(context: Context): BackupConnectivityMonitor = instance ?: BackupConnectivityMonitor(context.applicationContext)
            .also { instance = it }
    }
}
