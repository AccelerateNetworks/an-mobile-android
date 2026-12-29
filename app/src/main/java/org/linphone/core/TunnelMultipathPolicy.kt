/*
 * an-tunnel multipath: the decisions of TunnelMultipath, without Android types so they can be
 * unit tested.
 */
package org.linphone.core

object TunnelMultipathPolicy {
    const val MODE_OFF = 0
    const val MODE_STANDBY = 1
    const val MODE_DUPLICATE = 2

    // [tunnel] an_multipath values, in the order of the Settings list
    val VALUES = listOf("off", "standby", "duplicate")

    // Same parsing as the SDK (TunnelManager::applyMultipathMode): anything else is off
    fun parseMode(value: String?): Int {
        return when (value?.trim()?.lowercase()) {
            "standby", "1" -> MODE_STANDBY
            "duplicate", "2" -> MODE_DUPLICATE
            else -> MODE_OFF
        }
    }

    fun valueOf(index: Int): String = VALUES.getOrElse(index) { "off" }

    enum class Decision {
        // nothing to do for this call
        OFF,
        TUNNEL_NOT_IN_USE,

        // the default network is not Wi-Fi (yet): watch it while the call lasts
        WAIT_FOR_WIFI,

        // Wi-Fi is the default network: it is path 0, cellular is requested for path 1
        START
    }

    fun decide(mode: Int, tunnelInUse: Boolean, defaultIsWifi: Boolean): Decision {
        return when {
            mode == MODE_OFF -> Decision.OFF
            !tunnelInUse -> Decision.TUNNEL_NOT_IN_USE
            !defaultIsWifi -> Decision.WAIT_FOR_WIFI
            else -> Decision.START
        }
    }
}
