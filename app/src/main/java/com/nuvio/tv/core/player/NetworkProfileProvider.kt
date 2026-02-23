package com.nuvio.tv.core.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

enum class NetworkTier {
    VERY_SLOW,
    SLOW,
    MEDIUM,
    FAST,
    VERY_FAST,
    GIGABIT;

    companion object {
        fun fromMbps(mbps: Double): NetworkTier = when {
            mbps < 3.0 -> VERY_SLOW
            mbps < 10.0 -> SLOW
            mbps < 35.0 -> MEDIUM
            mbps < 120.0 -> FAST
            mbps < 350.0 -> VERY_FAST
            else -> GIGABIT
        }
    }
}

data class NetworkSnapshot(
    val downstreamMbps: Double,
    val tier: NetworkTier
)

@Singleton
class NetworkProfileProvider @Inject constructor(
    @ApplicationContext private val context: Context
) {
    fun snapshot(): NetworkSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val kbps = caps?.linkDownstreamBandwidthKbps ?: 0
        val hasWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val hasCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val hasEthernet = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true

        val fallbackMbps = when {
            hasEthernet -> 120.0
            hasWifi -> 55.0
            hasCellular -> 18.0
            else -> 12.0
        }
        val downstreamMbps = max(if (kbps > 0) kbps / 1000.0 else fallbackMbps, 1.0)
        return NetworkSnapshot(
            downstreamMbps = downstreamMbps,
            tier = NetworkTier.fromMbps(downstreamMbps)
        )
    }
}
