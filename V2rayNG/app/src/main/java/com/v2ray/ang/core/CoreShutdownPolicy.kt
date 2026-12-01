package com.v2ray.ang.core

/**
 * Native StopLoop always invokes the Kotlin shutdown callback.
 * That callback used to call stopService(), which dropped the VPN on every
 * in-place core swap (auto-switch, subscription reload) and then tried to
 * start a new foreground service from the background. Android 12+ blocks
 * that start, so the key stayed off.
 *
 * A user stop and Android revoke already tear the tunnel down in
 * [com.v2ray.ang.service.CoreVpnService]. The callback must not do it again.
 */
fun shouldStopVpnFromCoreCallback(inPlaceSwap: Boolean, userInitiatedStop: Boolean): Boolean {
    return when {
        inPlaceSwap -> false
        userInitiatedStop -> false
        else -> false
    }
}

/** A dead core is restarted on the same TUN. Giving up turns the key off by itself. */
fun shouldStopVpnWhenCoreStaysDead(): Boolean = false
