package com.v2ray.ang

import com.v2ray.ang.core.shouldStopVpnFromCoreCallback
import com.v2ray.ang.core.shouldStopVpnWhenCoreStaysDead
import org.junit.Assert.assertFalse
import org.junit.Test

class CoreShutdownPolicyTest {

    @Test
    fun coreCallbackNeverDropsTheVpn() {
        assertFalse(shouldStopVpnFromCoreCallback(inPlaceSwap = true, userInitiatedStop = false))
        assertFalse(shouldStopVpnFromCoreCallback(inPlaceSwap = false, userInitiatedStop = true))
        assertFalse(shouldStopVpnFromCoreCallback(inPlaceSwap = false, userInitiatedStop = false))
    }

    @Test
    fun deadCoreDoesNotDropTheVpn() {
        assertFalse(shouldStopVpnWhenCoreStaysDead())
    }
}
