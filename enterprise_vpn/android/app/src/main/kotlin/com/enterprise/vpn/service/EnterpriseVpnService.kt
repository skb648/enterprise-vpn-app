package com.enterprise.vpn.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.enterprise.vpn.MainActivity
import com.enterprise.vpn.R
import com.enterprise.vpn.model.*
import com.enterprise.vpn.util.CrashHandler
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * ═══════════════════════════════════════════════════════════════════════════
 * Enterprise VPN Service - COMPLETE FIX FOR ALL ISSUES
 * ═══════════════════════════════════════════════════════════════════════════
 *
 * FIX #1: BYPASS ROUTING LOOP
 *    - builder.addDisallowedApplication(packageName) is MANDATORY
 *    - VPN app's traffic bypasses the tunnel
 *
 * FIX #2: DNS DEADLOCK & IP RESOLUTION
 *    - Resolve proxy hostname to IPv4 BEFORE starting TUN
 *    - Pass raw IP address to proxy engine (never a hostname)
 *    - Explicit DNS servers: 8.8.8.8, 8.8.4.4, 1.1.1.1
 *
 * FIX #3: ANR (Thread Blocking)
 *    - ALL blocking operations on background thread
 *    - MethodChannel returns IMMEDIATELY
 *    - Heavy work on CoroutineScope(Dispatchers.IO)
 *
 * FIX #4: NATIVE ABI CRASHES
 *    - See build.gradle for ndk { abiFilters ... } configuration
 *
 * ═══════════════════════════════════════════════════════════════════════════
 */
class EnterpriseVpnService : VpnService() {

    companion object {
        private const val TAG = "EnterpriseVpnService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "enterprise_vpn_channel"

        const val ACTION_CONNECT = "com.enterprise.vpn.CONNECT"
        const val ACTION_DISCONNECT = "com.enterprise.vpn.DISCONNECT"

        // Static instance for VpnServiceManager access
        private val _instance = AtomicReference<EnterpriseVpnService?>(null)
        val instance: EnterpriseVpnService? get() = _instance.get()

        // State flows for Flutter
        private val _statusFlow = MutableStateFlow(VpnStatus())
        val statusFlow: StateFlow<VpnStatus> = _statusFlow.asStateFlow()

        private val _eventFlow = MutableStateFlow<VpnEvent?>(null)
        val eventFlow: StateFlow<VpnEvent?> = _eventFlow.asStateFlow()

        private val _trafficFlow = MutableStateFlow(TrafficStats())
        val trafficFlow: StateFlow<TrafficStats> = _trafficFlow.asStateFlow()

        fun updateEvent(event: VpnEvent) {
            _eventFlow.value = event
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // VPN STATE
    // ═══════════════════════════════════════════════════════════════════════

    private var vpnInterface: ParcelFileDescriptor? = null
    private var vpnInputStream: FileInputStream? = null
    private var vpnOutputStream: FileOutputStream? = null
    private var proxyEngine: VpnProxyEngine? = null

    // Resolved IP address (CRITICAL: Never pass hostname to proxy!)
    private var resolvedProxyIp: String? = null
    private var currentConfig: VpnConfig? = null

    // Thread-safe state
    private val isRunning = AtomicBoolean(false)
    private val isConnecting = AtomicBoolean(false)
    private val shouldStop = AtomicBoolean(false)

    // Traffic stats
    private val totalBytesIn = AtomicLong(0)
    private val totalBytesOut = AtomicLong(0)

    // ═══════════════════════════════════════════════════════════════════════
    // BACKGROUND SCOPE - ALL heavy operations run here
    // ═══════════════════════════════════════════════════════════════════════

    private val vpnScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var connectionJob: Job? = null

    // ═══════════════════════════════════════════════════════════════════════
    // LIFECYCLE
    // ═══════════════════════════════════════════════════════════════════════

    override fun onCreate() {
        super.onCreate()
        _instance.set(this)
        CrashHandler.init(this)
        createNotificationChannel()
        Log.i(TAG, "═════════════════════════════════════════════════════")
        Log.i(TAG, "VPN Service Created")
        Log.i(TAG, "═════════════════════════════════════════════════════")
    }

    override fun onDestroy() {
        Log.i(TAG, "VPN Service Destroying...")
        shouldStop.set(true)
        cleanup()
        _instance.set(null)
        vpnScope.cancel()
        super.onDestroy()
    }

    /**
     * ═══════════════════════════════════════════════════════════════════════
     * onStartCommand - RETURNS IMMEDIATELY (NO BLOCKING!)
     * ═══════════════════════════════════════════════════════════════════════
     * 
     * This MUST return within milliseconds to prevent ANR.
     * All work is delegated to background coroutine.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand: ${intent?.action}")

        when (intent?.action) {
            ACTION_CONNECT -> {
                val configJson = intent.getStringExtra("config")
                if (configJson != null) {
                    try {
                        val config = VpnConfig.fromJson(configJson)
                        // START ON BACKGROUND - Returns immediately!
                        startConnectionAsync(config)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to parse config: ${e.message}")
                        sendError("Invalid configuration")
                    }
                } else {
                    Log.e(TAG, "No config in intent!")
                    sendError("No configuration provided")
                }
            }
            ACTION_DISCONNECT -> {
                disconnect()
            }
        }

        // RETURN IMMEDIATELY - Do NOT wait for anything
        return START_STICKY
    }

    /**
     * ═══════════════════════════════════════════════════════════════════════
     * START CONNECTION ASYNC - Non-blocking entry point
     * ═══════════════════════════════════════════════════════════════════════
     */
    private fun startConnectionAsync(config: VpnConfig) {
        if (isConnecting.get()) {
            Log.w(TAG, "Already connecting, ignoring")
            return
        }

        isConnecting.set(true)
        shouldStop.set(false)

        // Start foreground FIRST (required, fast)
        try {
            startForeground(NOTIFICATION_ID, createNotification("Connecting..."))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground: ${e.message}")
        }

        // Update UI state
        updateState(VpnConnectionState.CONNECTING)
        sendEvent(VpnEventType.CONNECTING, "Connecting...")

        // ═══════════════════════════════════════════════════════════════
        // LAUNCH ON BACKGROUND THREAD (Dispatchers.IO)
        // This is CRITICAL to prevent ANR!
        // ═══════════════════════════════════════════════════════════════
        connectionJob = vpnScope.launch {
            try {
                performConnectionOnBackgroundThread(config)
            } catch (e: CancellationException) {
                Log.i(TAG, "Connection cancelled")
                updateState(VpnConnectionState.DISCONNECTED)
            } catch (e: Exception) {
                Log.e(TAG, "Connection failed", e)
                handleConnectionError(e)
            } finally {
                isConnecting.set(false)
            }
        }

        Log.i(TAG, "✅ Connection job launched on background thread")
    }

    /**
     * ═══════════════════════════════════════════════════════════════════════
     * PERFORM CONNECTION - ALL BLOCKING OPERATIONS HERE
     * ═══════════════════════════════════════════════════════════════════════
     * 
     * This runs on Dispatchers.IO - NEVER on main thread!
     */
    private suspend fun performConnectionOnBackgroundThread(config: VpnConfig) {
        Log.i(TAG, "═════════════════════════════════════════════════════")
        Log.i(TAG, "performConnectionOnBackgroundThread()")
        Log.i(TAG, "Thread: ${Thread.currentThread().name}")
        Log.i(TAG, "═════════════════════════════════════════════════════")

        // Validate config
        if (!config.isValid()) {
            throw VpnConnectionException("Invalid configuration", "CONFIG_ERROR")
        }

        currentConfig = config
        val server = config.server!!

        // Check network
        if (!isNetworkAvailable()) {
            throw VpnConnectionException("No network available", "NO_NETWORK")
        }

        // ═══════════════════════════════════════════════════════════════
        // FIX #2: RESOLVE HOSTNAME TO IP BEFORE STARTING VPN
        // ═══════════════════════════════════════════════════════════════
        // CRITICAL: Never pass a hostname to tun2socks/proxy engine!
        // DNS resolution must happen BEFORE TUN interface is created
        // because once TUN is up, DNS goes through the VPN tunnel!
        
        Log.i(TAG, "═════════════════════════════════════════════════════")
        Log.i(TAG, "STEP 1: RESOLVING HOSTNAME TO IP ADDRESS")
        Log.i(TAG, "═════════════════════════════════════════════════════")
        Log.i(TAG, "Original hostname: ${server.serverIp}")

        resolvedProxyIp = resolveHostnameToIp(server.serverIp)
        
        if (resolvedProxyIp == null) {
            throw VpnConnectionException(
                "Failed to resolve hostname: ${server.serverIp}",
                "DNS_RESOLUTION_FAILED"
            )
        }

        Log.i(TAG, "✅ RESOLVED: ${server.serverIp} → $resolvedProxyIp")
        Log.i(TAG, "   This IP will be used for proxy connection")

        // Create config with resolved IP
        val resolvedConfig = config.copy(
            server = server.copy(serverIp = resolvedProxyIp!!)
        )

        // Test server connectivity with resolved IP
        Log.i(TAG, "═════════════════════════════════════════════════════")
        Log.i(TAG, "STEP 2: TESTING SERVER CONNECTIVITY")
        Log.i(TAG, "═════════════════════════════════════════════════════")
        
        val serverReachable = testServerConnectivity(resolvedProxyIp!!, server.port)
        if (!serverReachable) {
            throw VpnConnectionException(
                "Cannot reach server at $resolvedProxyIp:${server.port}",
                "SERVER_UNREACHABLE"
            )
        }
        Log.i(TAG, "✅ Server is reachable")

        // ═══════════════════════════════════════════════════════════════
        // STEP 3: ESTABLISH VPN INTERFACE
        // ═══════════════════════════════════════════════════════════════
        Log.i(TAG, "═════════════════════════════════════════════════════")
        Log.i(TAG, "STEP 3: ESTABLISHING VPN INTERFACE")
        Log.i(TAG, "═════════════════════════════════════════════════════")

        vpnInterface = establishVpnInterface(resolvedConfig)

        if (vpnInterface == null) {
            throw VpnConnectionException("Failed to establish VPN interface", "VPN_INTERFACE_ERROR")
        }

        vpnInputStream = FileInputStream(vpnInterface!!.fileDescriptor)
        vpnOutputStream = FileOutputStream(vpnInterface!!.fileDescriptor)

        Log.i(TAG, "✅ VPN interface established")

        // ═══════════════════════════════════════════════════════════════
        // STEP 4: START PROXY ENGINE
        // ═══════════════════════════════════════════════════════════════
        Log.i(TAG, "═════════════════════════════════════════════════════")
        Log.i(TAG, "STEP 4: STARTING PROXY ENGINE")
        Log.i(TAG, "═════════════════════════════════════════════════════")

        proxyEngine = VpnProxyEngine(this, resolvedConfig)
        val engineStarted = proxyEngine!!.start(vpnInputStream!!, vpnOutputStream!!)

        if (!engineStarted) {
            throw VpnConnectionException("Failed to start proxy engine", "PROXY_ERROR")
        }

        isRunning.set(true)

        // Success!
        updateState(VpnConnectionState.CONNECTED)
        sendEvent(VpnEventType.CONNECTED, "Connected to ${server.name ?: resolvedProxyIp}")
        updateNotification("Connected to ${server.name ?: "VPN"}")

        Log.i(TAG, "═════════════════════════════════════════════════════")
        Log.i(TAG, "✅✅✅ VPN FULLY CONNECTED! ✅✅✅")
        Log.i(TAG, "═════════════════════════════════════════════════════")
    }

    /**
     * ═══════════════════════════════════════════════════════════════════════
     * FIX #2: RESOLVE HOSTNAME TO IP ADDRESS
     * ═══════════════════════════════════════════════════════════════════════
     * 
     * MUST be done BEFORE TUN interface is established!
     * Once TUN is up, DNS queries go through the VPN tunnel.
     */
    private fun resolveHostnameToIp(hostname: String): String? {
        return try {
            // Check if already an IP address
            if (hostname.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$"))) {
                Log.i(TAG, "Already an IP address: $hostname")
                return hostname
            }

            Log.i(TAG, "Resolving hostname: $hostname")
            
            // Resolve using Java DNS (uses system DNS before VPN is up)
            val addresses = InetAddress.getAllByName(hostname)
            
            // Prefer IPv4
            for (addr in addresses) {
                val ip = addr.hostAddress
                if (ip != null && ip.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$"))) {
                    Log.i(TAG, "Resolved IPv4: $hostname → $ip")
                    return ip
                }
            }

            // Fall back to first address
            val firstIp = addresses.firstOrNull()?.hostAddress
            if (firstIp != null) {
                Log.i(TAG, "Using first resolved: $hostname → $firstIp")
                return firstIp
            }

            Log.e(TAG, "No IP addresses found for $hostname")
            null

        } catch (e: Exception) {
            Log.e(TAG, "DNS resolution failed for $hostname: ${e.message}")
            null
        }
    }

    /**
     * Test server connectivity
     */
    private fun testServerConnectivity(ip: String, port: Int): Boolean {
        val socket = Socket()
        return try {
            Log.d(TAG, "Testing connection to $ip:$port")

            // CRITICAL: Protect socket from VPN routing
            val protected = protect(socket)
            if (!protected) {
                Log.w(TAG, "Could not protect test socket")
            }

            socket.soTimeout = 10000
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, port), 10000)

            Log.i(TAG, "✅ Connection test passed")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Connection test failed: ${e.message}")
            false
        } finally {
            try { socket.close() } catch (e: Exception) { }
        }
    }

    /**
     * ═══════════════════════════════════════════════════════════════════════
     * ESTABLISH VPN INTERFACE - THE CRITICAL CONFIGURATION!
     * ═══════════════════════════════════════════════════════════════════════
     */
    private fun establishVpnInterface(config: VpnConfig): ParcelFileDescriptor? {
        return try {
            Log.i(TAG, "═════════════════════════════════════════════════════")
            Log.i(TAG, "BUILDING VPN INTERFACE")
            Log.i(TAG, "═════════════════════════════════════════════════════")

            val builder = Builder()
                .setSession("Enterprise VPN")
                .setMtu(config.mtu)

            // ═══════════════════════════════════════════════════════════
            // VIRTUAL NETWORK CONFIGURATION
            // ═══════════════════════════════════════════════════════════
            builder.addAddress("10.0.0.2", 24)
            Log.i(TAG, "Virtual IP: 10.0.0.2/24")

            // ═══════════════════════════════════════════════════════════
            // ROUTE ALL TRAFFIC
            // ═══════════════════════════════════════════════════════════
            builder.addRoute("0.0.0.0", 0)
            Log.i(TAG, "Route: 0.0.0.0/0 (ALL traffic)")

            // ═══════════════════════════════════════════════════════════
            // FIX #1: CRITICAL - EXCLUDE OWN APP FROM VPN!
            // ═══════════════════════════════════════════════════════════
            // WITHOUT THIS, THE VPN APP'S TRAFFIC GETS ROUTED
            // BACK INTO THE TUN INTERFACE, CREATING AN INFINITE LOOP!
            try {
                builder.addDisallowedApplication(packageName)
                Log.i(TAG, "═════════════════════════════════════════════════════")
                Log.i(TAG, "✅✅✅ FIX #1: APP EXCLUDED FROM VPN!")
                Log.i(TAG, "   Package: $packageName")
                Log.i(TAG, "   → VPN app traffic bypasses tunnel")
                Log.i(TAG, "   → Proxy socket connects DIRECTLY to internet")
                Log.i(TAG, "   → NO ROUTING LOOP!")
                Log.i(TAG, "═════════════════════════════════════════════════════")
            } catch (e: Exception) {
                Log.e(TAG, "═════════════════════════════════════════════════════")
                Log.e(TAG, "❌❌❌ FATAL: Failed to exclude app from VPN!")
                Log.e(TAG, "   Error: ${e.message}")
                Log.e(TAG, "   INTERNET WILL NOT WORK!")
                Log.e(TAG, "═════════════════════════════════════════════════════")
            }

            // ═══════════════════════════════════════════════════════════
            // FIX #2: EXPLICIT DNS SERVERS
            // ═══════════════════════════════════════════════════════════
            builder.addDnsServer("8.8.8.8")
            builder.addDnsServer("8.8.4.4")
            builder.addDnsServer("1.1.1.1")
            builder.addDnsServer("1.0.0.1")
            Log.i(TAG, "DNS: 8.8.8.8, 8.8.4.4, 1.1.1.1, 1.0.0.1")

            // ═══════════════════════════════════════════════════════════
            // PREVENT OS NETWORK SWITCHING
            // ═══════════════════════════════════════════════════════════
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                try {
                    builder.setUnderlyingNetworks(null)
                    Log.i(TAG, "Underlying networks: null (prevents network flap)")
                } catch (e: Exception) {
                    Log.w(TAG, "Could not set underlying networks: ${e.message}")
                }
            }

            // ═══════════════════════════════════════════════════════════
            // SPLIT TUNNELING
            // ═══════════════════════════════════════════════════════════
            if (config.splitTunnelEnabled && config.excludedApps.isNotEmpty()) {
                Log.i(TAG, "Split tunnel: ${config.excludedApps.size} apps excluded")
                for (pkg in config.excludedApps) {
                    try {
                        builder.addDisallowedApplication(pkg)
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not exclude $pkg")
                    }
                }
            }

            // ═══════════════════════════════════════════════════════════
            // ESTABLISH
            // ═══════════════════════════════════════════════════════════
            Log.i(TAG, "Calling builder.establish()...")
            val fd = builder.establish()

            if (fd != null) {
                Log.i(TAG, "═════════════════════════════════════════════════════")
                Log.i(TAG, "✅ VPN INTERFACE ESTABLISHED")
                Log.i(TAG, "═════════════════════════════════════════════════════")
                Log.i(TAG, "Configuration:")
                Log.i(TAG, "  Virtual IP: 10.0.0.2/24")
                Log.i(TAG, "  Route: 0.0.0.0/0")
                Log.i(TAG, "  DNS: 8.8.8.8, 8.8.4.4, 1.1.1.1")
                Log.i(TAG, "  App Excluded: $packageName ← FIXES ROUTING LOOP!")
                Log.i(TAG, "  Proxy IP: $resolvedProxyIp ← RESOLVED HOSTNAME!")
                Log.i(TAG, "═════════════════════════════════════════════════════")
            } else {
                Log.e(TAG, "❌ builder.establish() returned NULL")
            }

            fd

        } catch (e: Exception) {
            Log.e(TAG, "❌ Failed to establish VPN: ${e.message}", e)
            null
        }
    }

    /**
     * Disconnect VPN
     */
    fun disconnect() {
        Log.i(TAG, "Disconnecting...")

        shouldStop.set(true)
        isRunning.set(false)
        isConnecting.set(false)

        cleanup()

        updateState(VpnConnectionState.DISCONNECTED)
        sendEvent(VpnEventType.DISCONNECTED, "Disconnected")

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (e: Exception) { }

        stopSelf()
    }

    private fun cleanup() {
        proxyEngine?.stop()
        proxyEngine = null

        try { vpnInputStream?.close() } catch (e: Exception) { }
        try { vpnOutputStream?.close() } catch (e: Exception) { }
        try { vpnInterface?.close() } catch (e: Exception) { }

        vpnInputStream = null
        vpnOutputStream = null
        vpnInterface = null

        connectionJob?.cancel()
        connectionJob = null

        totalBytesIn.set(0)
        totalBytesOut.set(0)
    }

    // ═══════════════════════════════════════════════════════════════════════
    // HELPER METHODS
    // ═══════════════════════════════════════════════════════════════════════

    private fun handleConnectionError(e: Throwable) {
        val errorMessage = when (e) {
            is VpnConnectionException -> e.message ?: "Connection failed"
            else -> "${e.javaClass.simpleName}: ${e.message}"
        }
        Log.e(TAG, "Connection error: $errorMessage", e)
        sendError(errorMessage)
        updateState(VpnConnectionState.ERROR, errorMessage)
        updateNotification("Failed: ${e.message}")
    }

    private fun updateState(state: VpnConnectionState, errorMessage: String? = null) {
        _statusFlow.value = _statusFlow.value.copy(
            state = state,
            errorMessage = errorMessage,
            serverName = currentConfig?.server?.name,
            serverIp = resolvedProxyIp ?: currentConfig?.server?.serverIp,
            serverPort = currentConfig?.server?.port,
            protocol = currentConfig?.server?.protocol,
            connectedAt = if (state == VpnConnectionState.CONNECTED) System.currentTimeMillis() else null
        )
    }

    private fun sendEvent(type: VpnEventType, message: String, data: Map<String, Any?>? = null) {
        _eventFlow.value = VpnEvent(type, message, System.currentTimeMillis(), data)
    }

    private fun sendError(message: String) {
        sendEvent(VpnEventType.ERROR, message)
    }

    fun updateTraffic(bytesIn: Long, bytesOut: Long) {
        totalBytesIn.addAndGet(bytesIn)
        totalBytesOut.addAndGet(bytesOut)
        _trafficFlow.value = TrafficStats(
            bytesIn = totalBytesIn.get(),
            bytesOut = totalBytesOut.get()
        )
        _statusFlow.value = _statusFlow.value.copy(
            bytesIn = totalBytesIn.get(),
            bytesOut = totalBytesOut.get()
        )
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: Exception) {
            true
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // NOTIFICATIONS
    // ═══════════════════════════════════════════════════════════════════════

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "VPN Status", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "VPN connection status"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun createNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val disconnectIntent = Intent(this, EnterpriseVpnService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPending = PendingIntent.getService(
            this, 1, disconnectIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Enterprise VPN")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_vpn_notification)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", disconnectPending)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Enterprise VPN")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_vpn_notification)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build()
        }
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, createNotification(text))
        } catch (e: Exception) { }
    }

    fun isVpnRunning(): Boolean = isRunning.get()
    fun getCurrentConfig(): VpnConfig? = currentConfig
    fun getResolvedProxyIp(): String? = resolvedProxyIp
}
