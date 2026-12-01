package com.v2ray.ang.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.StrictMode
import androidx.annotation.RequiresApi
import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.LOOPBACK
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.contracts.Tun2SocksControl
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.core.shouldStopVpnWhenCoreStaysDead
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.MyContextWrapper
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.SoftReference

@SuppressLint("VpnServicePolicy")
class CoreVpnService : VpnService(), ServiceControl {
    private lateinit var mInterface: ParcelFileDescriptor
    private var isRunning = false
    private var tun2SocksService: Tun2SocksControl? = null

    // Runs in this foreground Service (not tied to MainActivity's lifecycle) so the
    // tunnel health-check / auto-switch keeps working while the app is backgrounded
    // or its Activity gets destroyed by the OS — this Service is what actually stays alive.
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdogJob: Job? = null
    private var tunnelFailCount = 0

    /**destroy
     * Unfortunately registerDefaultNetworkCallback is going to return our VPN interface: https://android.googlesource.com/platform/frameworks/base/+/dda156ab0c5d66ad82bdcf76cda07cbc0a9c8a2e
     *
     * This makes doing a requestNetwork with REQUEST necessary so that we don't get ALL possible networks that
     * satisfies default network capabilities but only THE default network. Unfortunately we need to have
     * android.permission.CHANGE_NETWORK_STATE to be able to call requestNetwork.
     *
     * Source: https://android.googlesource.com/platform/frameworks/base/+/2df4c7d/services/core/java/com/android/server/ConnectivityService.java#887
     */
    @delegate:RequiresApi(Build.VERSION_CODES.P)
    private val defaultNetworkRequest by lazy {
        NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .build()
    }

    private val connectivity by lazy { getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager }

    @delegate:RequiresApi(Build.VERSION_CODES.P)
    private val defaultNetworkCallback by lazy {
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                setUnderlyingNetworks(arrayOf(network))
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                // it's a good idea to refresh capabilities
                setUnderlyingNetworks(arrayOf(network))
            }

            override fun onLost(network: Network) {
                // Don't go to null here: that forces a hard blackout (no underlying
                // network at all) for the gap between losing this network and
                // onAvailable() for its replacement — which on Wi-Fi association/DHCP
                // can take several seconds. Keep the old (likely dead) binding until
                // the real replacement arrives; same failure mode, no artificial gap.
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service created")
        val policy = StrictMode.ThreadPolicy.Builder().permitAll().build()
        StrictMode.setThreadPolicy(policy)
        CoreServiceManager.serviceControl = SoftReference(this)
    }

    override fun onRevoke() {
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: Permission revoked")
        stopWatchdog()
        stopAllService()
    }

//    override fun onLowMemory() {
//        stopV2Ray()
//        super.onLowMemory()
//    }

    override fun onDestroy() {
        super.onDestroy()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service destroyed")
        watchdogScope.cancel()
        // Clear the process-wide hev flag even when this instance never stored the tunnel.
        TProxyService.stopNative()
        tun2SocksService = null

        // Ensure VPN interface is properly closed when the service is destroyed without
        // going through stopAllService() (e.g. when killed unexpectedly). isRunning is
        // set to false at the start of stopAllService(), so this guard prevents a double-close.
        if (isRunning) {
            try {
                if (::mInterface.isInitialized) {
                    mInterface.close()
                    LogUtil.i(AppConfig.TAG, "StartCore-VPN: VPN interface closed in onDestroy")
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to close interface in onDestroy", e)
            }
        }

        NotificationManager.cancelNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service command received")
        // A second start must not rebuild the TUN. setupVpnService() closes the
        // live interface, and a failed core start then used to stop the VPN.
        if (isRunning && ::mInterface.isInitialized) {
            NotificationManager.showNotification(null)
            if (!CoreServiceManager.isRunning()) {
                val started = CoreServiceManager.startCoreLoop(mInterface, keepTunnel = true)
                if (started && SettingsManager.isUsingHevTun()) runTun2socks()
            }
            startWatchdog()
            return START_STICKY
        }
        NotificationManager.showNotification(null)
        setupVpnService()
        startService()
        startWatchdog()
        return START_STICKY
    }

    override fun getService(): Service {
        return this
    }

    override fun startService() {
        if (!::mInterface.isInitialized) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Interface not initialized")
            return
        }
        if (!CoreServiceManager.startCoreLoop(mInterface)) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to start core loop")
            if (!MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_SELECT)) {
                stopAllService()
            }
            return
        }
    }

    override fun stopService() {
        stopWatchdog()
        stopAllService(true)
    }

    /**
     * Restarts the core in place: stops only the core loop (isForced=false keeps this
     * foreground Service, its notification, and the VPN interface alive) and re-delivers
     * a start intent to this already-foreground Service — the same pattern checkTunnelAndSwitch()
     * uses for auto-switch. Re-delivering to an already-foreground Service is exempt from
     * Android 12+'s "no new foreground service from background" restriction, unlike a fresh
     * stopService()+startVService() which was silently failing when triggered from a background
     * caller (SubscriptionUpdater's periodic WorkManager task, notification restart action).
     */
    override fun restartService() {
        watchdogScope.launch {
            CoreServiceManager.stopCoreLoop(notifyUi = false)?.join()
            if (::mInterface.isInitialized) {
                if (!CoreServiceManager.startCoreLoop(mInterface, keepTunnel = true)) {
                    LogUtil.e(AppConfig.TAG, "StartCore-VPN: In-place restart failed to start core")
                }
            }
            startWatchdog()
        }
    }

    override fun ensureWatchdog() {
        startWatchdog()
    }

    override fun vpnProtect(socket: Int): Boolean {
        return protect(socket)
    }

    override fun attachBaseContext(newBase: Context?) {
        val context = newBase?.let {
            MyContextWrapper.wrap(newBase, SettingsManager.getLocale())
        }
        super.attachBaseContext(context)
    }

    /**
     * Sets up the VPN service.
     * Prepares the VPN and configures it if preparation is successful.
     */
    private fun setupVpnService() {
        val prepare = prepare(this)
        if (prepare != null) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Permission not granted")
            stopSelf()
            return
        }

        // Quit hev before the old TUN fd is closed. Otherwise the next start
        // is ignored and the button stays green with no traffic.
        tun2SocksService?.stopTun2Socks()
        tun2SocksService = null
        TProxyService.stopNative()

        if (configureVpnService() != true) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Configuration failed")
            stopSelf()
            return
        }

        runTun2socks()
    }

    /**
     * Configures the VPN service.
     * @return True if the VPN service was configured successfully, false otherwise.
     */
    private fun configureVpnService(): Boolean {
        val builder = Builder()

        // Configure network settings (addresses, routing and DNS)
        configureNetworkSettings(builder)

        // Configure app-specific settings (session name and per-app proxy)
        configurePerAppProxy(builder)

        // Close the old interface since the parameters have been changed
        try {
            if (::mInterface.isInitialized) {
                mInterface.close()
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Failed to close old interface", e)
        }

        // Configure platform-specific features
        configurePlatformFeatures(builder)

        // Create a new interface using the builder and save the parameters
        try {
            mInterface = builder.establish()!!
            isRunning = true
            return true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to establish VPN interface", e)
            stopAllService()
        }
        return false
    }

    /**
     * Configures the basic network settings for the VPN.
     * This includes IP addresses, routing rules, and DNS servers.
     *
     * @param builder The VPN Builder to configure
     */
    private fun configureNetworkSettings(builder: Builder) {
        val vpnConfig = SettingsManager.getCurrentVpnInterfaceAddressConfig()
        val bypassLan = SettingsManager.routingRulesetsBypassLan()

        // Configure IPv4 settings
        builder.setMtu(SettingsManager.getVpnMtu())
        builder.addAddress(vpnConfig.ipv4Client, 30)

        // Configure routing rules
        if (bypassLan) {
            AppConfig.ROUTED_IP_LIST.forEach {
                val addr = it.split('/')
                builder.addRoute(addr[0], addr[1].toInt())
            }
        } else {
            builder.addRoute("0.0.0.0", 0)
        }

        // Configure IPv6 — enabled by default so IPv6 traffic routes through VPN
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_IPV6_ENABLED, true)) {
            builder.addAddress(vpnConfig.ipv6Client, 126)
            if (bypassLan) {
                builder.addRoute("2000::", 3) // Currently only 1/8 of total IPv6 is in use
                builder.addRoute("fc00::", 18) // Xray-core default FakeIPv6 Pool
            } else {
                builder.addRoute("::", 0)
            }
        }

        // Configure DNS servers
        //if (MmkvManager.decodeSettingsBool(AppConfig.PREF_LOCAL_DNS_ENABLED) == true) {
        //  builder.addDnsServer(PRIVATE_VLAN4_ROUTER)
        //} else {
        SettingsManager.getVpnDnsServers().forEach {
            if (Utils.isPureIpAddress(it)) {
                builder.addDnsServer(it)
            }
        }

        //builder.setSession(V2RayServiceManager.getRunningServerName())
    }

    /**
     * Configures platform-specific VPN features for different Android versions.
     *
     * @param builder The VPN Builder to configure
     */
    private fun configurePlatformFeatures(builder: Builder) {
        // Android P (API 28) and above: Configure network callbacks
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                connectivity.requestNetwork(defaultNetworkRequest, defaultNetworkCallback)
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to request network", e)
            }
        }

        // Android Q (API 29) and above: Configure metering and HTTP proxy
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_APPEND_HTTP_PROXY)) {
                builder.setHttpProxy(ProxyInfo.buildDirectProxy(LOOPBACK, SettingsManager.getHttpPort()))
            }
        }
    }

    /**
     * Configures per-app proxy rules for the VPN builder.
     *
     * - If per-app proxy is not enabled, disallow the VPN service's own package.
     * - If no apps are selected, disallow the VPN service's own package.
     * - If bypass mode is enabled, disallow all selected apps (including self).
     * - If proxy mode is enabled, only allow the selected apps (excluding self).
     *
     * @param builder The VPN Builder to configure.
     */
    private fun configurePerAppProxy(builder: Builder) {
        val selfPackageName = BuildConfig.APPLICATION_ID

        // If per-app proxy is not enabled, disallow the VPN service's own package and return
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY) == false) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }

        // If no apps are selected, disallow the VPN service's own package and return
        val apps = MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PER_APP_PROXY_SET)
        if (apps.isNullOrEmpty()) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }

        val bypassApps = MmkvManager.decodeSettingsBool(AppConfig.PREF_BYPASS_APPS)
        // Handle the VPN service's own package according to the mode
        if (bypassApps) apps.add(selfPackageName) else apps.remove(selfPackageName)

        apps.forEach {
            try {
                if (bypassApps) {
                    // In bypass mode, disallow the selected apps
                    builder.addDisallowedApplication(it)
                } else {
                    // In proxy mode, only allow the selected apps
                    builder.addAllowedApplication(it)
                }
            } catch (e: PackageManager.NameNotFoundException) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to configure app", e)
            }
        }
    }

    /**
     * Runs the tun2socks process.
     * Starts the tun2socks process with the appropriate parameters.
     */
    private fun runTun2socks() {
        // Drop any previous native tunnel before attaching this interface.
        // A second start otherwise keeps reading the fd that setup just closed.
        tun2SocksService?.stopTun2Socks()
        tun2SocksService = null
        if (!SettingsManager.isUsingHevTun() || !::mInterface.isInitialized) return
        val tunnel = TProxyService(
            context = applicationContext,
            vpnInterface = mInterface,
            isRunningProvider = { isRunning },
            restartCallback = { runTun2socks() }
        )
        tun2SocksService = tunnel
        tunnel.startTun2Socks()
    }

    private fun stopAllService(isForced: Boolean = true): Job? {
//        val configName = defaultDPreference.getPrefString(PREF_CURR_CONFIG_GUID, "")
//        val emptyInfo = VpnNetworkInfo()
//        val info = loadVpnNetworkInfo(configName, emptyInfo)!! + (lastNetworkInfo ?: emptyInfo)
//        saveVpnNetworkInfo(configName, info)
        isRunning = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                connectivity.unregisterNetworkCallback(defaultNetworkCallback)
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "StartCore-VPN: Failed to unregister callback", e)
            }
        }

        tun2SocksService?.stopTun2Socks()
        tun2SocksService = null

        val stopJob = CoreServiceManager.stopCoreLoop(notifyUi = isForced)

        if (isForced) {
            //stopSelf has to be called ahead of mInterface.close(). otherwise v2ray core cannot be stooped
            //It's strage but true.
            //This can be verified by putting stopself() behind and call stopLoop and startLoop
            //in a row for several times. You will find that later created v2ray core report port in use
            //which means the first v2ray core somehow failed to stop and release the port.
            stopSelf()

            // Add a small delay to allow the async core stop operation to complete
            // before closing the VPN interface, preventing a race condition that can
            // leave the VPN icon in the status bar after stopping the service.
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                LogUtil.w(AppConfig.TAG, "StartCore-VPN: Sleep interrupted", e)
            }

            try {
                if (::mInterface.isInitialized) {
                    mInterface.close()
                    LogUtil.i(AppConfig.TAG, "StartCore-VPN: VPN interface closed")
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to close interface", e)
            }
        }
        return stopJob
    }

    /**
     * Periodic tunnel liveness check + auto-switch, moved here from MainActivity's
     * lifecycleScope: that job died whenever the OS destroyed the backgrounded Activity
     * (e.g. overnight with the screen off), leaving a silently dead tunnel behind a
     * still-"connected" notification with nothing left to detect or fix it. This Service
     * is the foreground component that actually survives that scenario.
     */
    private fun startWatchdog() {
        tunnelFailCount = 0
        watchdogJob?.cancel()
        watchdogJob = watchdogScope.launch {
            delay(20_000L)
            var loops = 0
            while (isRunning) {
                delay(15_000L)
                if (!isRunning) break
                loops++
                val auto = MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_SELECT)
                if (auto && loops % 12 == 0) {
                    val result = AngConfigManager.updateConfigViaSubAll()
                    if (result.expiredCount > 0) {
                        LogUtil.i(AppConfig.TAG, "Auto-switch: subscription 401, keeping tunnel")
                    }
                }
                if (!CoreServiceManager.isRunning()) {
                    recoverDeadCore()
                    continue
                }
                // Server switching stays opt-in. Without auto the same server is kept.
                if (auto) checkTunnelAndSwitch()
            }
        }
    }

    private fun stopWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    /**
     * VPN interface is up but xray is gone, so traffic would blackhole.
     * Restart the same server and leave the key on. The watchdog retries.
     */
    private fun recoverDeadCore() {
        if (!::mInterface.isInitialized) {
            LogUtil.e(AppConfig.TAG, "Tunnel: core dead and VPN interface is gone")
            return
        }
        LogUtil.w(AppConfig.TAG, "Tunnel: core dead, restarting without dropping VPN")
        val started = CoreServiceManager.startCoreLoop(mInterface, keepTunnel = true)
        if (started) {
            if (SettingsManager.isUsingHevTun()) runTun2socks()
            tunnelFailCount = 0
            return
        }
        if (shouldStopVpnWhenCoreStaysDead()) {
            stopAllService(true)
            return
        }
        LogUtil.e(AppConfig.TAG, "Tunnel: restart failed, VPN stays up and will retry")
    }

    /** Swap outbound in place. TUN, notification and watchdog stay up. */
    private suspend fun checkTunnelAndSwitch() {
        val guids = MmkvManager.decodeAllServerList()
        if (guids.size < 2) return
        val currentGuid = MmkvManager.getSelectServer() ?: guids[0]

        if (CoreServiceManager.measureTunnelDelay() >= 0) {
            tunnelFailCount = 0
            return
        }

        tunnelFailCount++
        val failThreshold = 5
        LogUtil.i(AppConfig.TAG, "Auto-switch: tunnel check failed ($tunnelFailCount/$failThreshold)")
        if (tunnelFailCount < failThreshold) return

        val sorted = CoreServiceManager.autoSwitchGuids(this)
        if (sorted.isEmpty()) return
        val currentIdx = sorted.indexOf(currentGuid)
        val nextGuid = sorted[(if (currentIdx >= 0) currentIdx + 1 else 0) % sorted.size]
        if (nextGuid == currentGuid) return
        LogUtil.i(AppConfig.TAG, "Auto-switch: tunnel dead, switching to $nextGuid")
        MmkvManager.setSelectServer(nextGuid)
        CoreServiceManager.stopCoreLoop(notifyUi = false)?.join()
        if (::mInterface.isInitialized) {
            if (!CoreServiceManager.startCoreLoop(mInterface, keepTunnel = true)) {
                LogUtil.e(AppConfig.TAG, "Auto-switch: failed to start next server, keeping TUN")
            }
        }
        tunnelFailCount = 0
    }
}

