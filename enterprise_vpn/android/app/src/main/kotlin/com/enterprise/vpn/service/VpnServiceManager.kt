package com.enterprise.vpn.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.util.Log
import com.enterprise.vpn.model.*
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * VPN Service Manager - NON-BLOCKING
 *
 * CRITICAL DESIGN:
 * 1. ALL MethodChannel.Result callbacks return IMMEDIATELY
 * 2. NO blocking operations on the main thread
 * 3. VPN service runs entirely on background threads
 * 4. State updates are sent via EventChannel/MethodChannel callbacks
 *
 * The connect() method returns success IMMEDIATELY after starting the service.
 * The actual VPN connection happens asynchronously in the background.
 */
object VpnServiceManager : MethodChannel.MethodCallHandler {

    private const val TAG = "VpnServiceManager"
    private const val VPN_PERMISSION_REQUEST = 1001

    private var channel: MethodChannel? = null
    private var context: Context? = null
    private var activity: Activity? = null

    // Use Main dispatcher for UI callbacks, but actual work is on IO
    private val managerScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var pendingResult: MethodChannel.Result? = null

    fun init(context: Context, activity: Activity, channel: MethodChannel) {
        this.context = context
        this.activity = activity
        this.channel = channel

        channel.setMethodCallHandler(this)
        startObservingState()

        Log.i(TAG, "VPN Service Manager initialized")
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        Log.d(TAG, "Method called: ${call.method}")

        when (call.method) {
            "connect" -> handleConnect(call, result)
            "disconnect" -> handleDisconnect(result)
            "getStatus" -> handleGetStatus(result)
            "getStats" -> handleGetStats(result)
            "hasVpnPermission" -> handleHasPermission(result)
            "requestVpnPermission" -> handleRequestPermission(result)
            "setHttpHeaders" -> handleSetHttpHeaders(call, result)
            "setSni" -> handleSetSni(call, result)
            "configure" -> handleConfigure(call, result)
            else -> result.notImplemented()
        }
    }

    /**
     * Handle connect request.
     *
     * CRITICAL: This method returns IMMEDIATELY with success.
     * The actual VPN connection happens asynchronously in the background.
     *
     * Flutter receives state updates via:
     * 1. onStatusChanged callback (state changes)
     * 2. onVpnEvent callback (events like CONNECTED, ERROR)
     * 3. vpnStateChanged callback (direct state notification)
     */
    @Suppress("UNCHECKED_CAST")
    private fun handleConnect(call: MethodCall, result: MethodChannel.Result) {
        try {
            Log.i(TAG, "======== handleConnect called ========")

            val configMap = call.arguments as? Map<String, Any?>
            if (configMap == null) {
                Log.e(TAG, "CONFIG_INVALID: configMap is null")
                result.error("CONFIG_INVALID", "Invalid configuration format", null)
                return
            }

            val serverMap = configMap["server"] as? Map<String, Any?>
            if (serverMap == null) {
                Log.e(TAG, "Server map is null")
                result.error("CONFIG_INVALID", "Server configuration missing", null)
                return
            }

            val config = VpnConfig.fromMap(configMap)
            Log.i(TAG, "Config: server=${config.server?.serverIp}:${config.server?.port}, valid=${config.isValid()}")

            if (!config.isValid()) {
                val errorMsg = buildString {
                    append("Invalid configuration: ")
                    if (config.server == null) {
                        append("server is null")
                    } else {
                        if (config.server!!.serverIp.isEmpty()) append("server address missing")
                        if (config.server!!.port <= 0) append(", invalid port")
                    }
                }
                Log.e(TAG, "CONFIG_INVALID: $errorMsg")
                result.error("CONFIG_INVALID", errorMsg, null)
                return
            }

            val ctx = context
            if (ctx == null) {
                result.error("NO_CONTEXT", "Context not available", null)
                return
            }

            // Check VPN permission
            try {
                val prepareIntent = VpnService.prepare(ctx)
                if (prepareIntent != null) {
                    Log.e(TAG, "VPN permission not granted")
                    result.error("PERMISSION_REQUIRED", "VPN permission not granted", null)
                    return
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error checking VPN permission", e)
                result.error("PERMISSION_ERROR", "Failed to check permission: ${e.message}", null)
                return
            }

            // =====================================================
            // CRITICAL: Start service and return IMMEDIATELY
            // =====================================================
            // The service will run on background threads
            // State updates will be sent via callbacks

            val intent = Intent(ctx, EnterpriseVpnService::class.java).apply {
                action = EnterpriseVpnService.ACTION_CONNECT
                putExtra("config", config.toJson())
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }

            // RETURN SUCCESS IMMEDIATELY
            // Do NOT wait for connection to complete
            result.success(mapOf(
                "success" to true,
                "error" to null,
                "errorCode" to null
            ))

            Log.i(TAG, "✅ VPN service start requested - returning success immediately")
            Log.i(TAG, "   Connection will proceed in background")

        } catch (e: Exception) {
            Log.e(TAG, "Failed to start VPN", e)
            result.error("CONNECTION_ERROR", "Failed to start VPN: ${e.message}", null)
        }
    }

    private fun handleDisconnect(result: MethodChannel.Result) {
        try {
            val ctx = context
            if (ctx == null) {
                result.error("NO_CONTEXT", "Context not available", null)
                return
            }

            val intent = Intent(ctx, EnterpriseVpnService::class.java).apply {
                action = EnterpriseVpnService.ACTION_DISCONNECT
            }
            ctx.startService(intent)

            result.success(true)
            Log.i(TAG, "VPN disconnect requested")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to disconnect VPN", e)
            result.error("DISCONNECT_ERROR", "Failed to disconnect: ${e.message}", null)
        }
    }

    private fun handleGetStatus(result: MethodChannel.Result) {
        val status = EnterpriseVpnService.statusFlow.value
        result.success(status.toMap())
    }

    private fun handleGetStats(result: MethodChannel.Result) {
        val stats = EnterpriseVpnService.trafficFlow.value
        result.success(stats.toMap())
    }

    private fun handleHasPermission(result: MethodChannel.Result) {
        try {
            val ctx = context
            if (ctx == null) {
                result.success(false)
                return
            }
            val hasPermission = VpnService.prepare(ctx) == null
            result.success(hasPermission)
        } catch (e: Exception) {
            Log.e(TAG, "Error checking VPN permission", e)
            result.success(false)
        }
    }

    private fun handleRequestPermission(result: MethodChannel.Result) {
        try {
            val act = activity
            if (act == null) {
                result.error("NO_ACTIVITY", "No activity available", null)
                return
            }

            val intent = VpnService.prepare(act)
            if (intent != null) {
                pendingResult = result
                act.startActivityForResult(intent, VPN_PERMISSION_REQUEST)
            } else {
                result.success(true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error requesting VPN permission", e)
            result.error("PERMISSION_ERROR", "Failed to request permission: ${e.message}", null)
        }
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == VPN_PERMISSION_REQUEST) {
            pendingResult?.let { result ->
                result.success(resultCode == Activity.RESULT_OK)
                pendingResult = null
            }
        }
    }

    private fun handleSetHttpHeaders(call: MethodCall, result: MethodChannel.Result) {
        result.success(true)
    }

    private fun handleSetSni(call: MethodCall, result: MethodChannel.Result) {
        result.success(true)
    }

    private fun handleConfigure(call: MethodCall, result: MethodChannel.Result) {
        try {
            val configMap = call.arguments as? Map<String, Any?>
            if (configMap == null) {
                result.error("CONFIG_INVALID", "Invalid configuration", null)
                return
            }

            val config = VpnConfig.fromMap(configMap)

            val ctx = context
            if (ctx == null) {
                result.error("NO_CONTEXT", "Context not available", null)
                return
            }

            val intent = Intent(ctx, EnterpriseVpnService::class.java).apply {
                action = EnterpriseVpnService.ACTION_CONNECT
                putExtra("config", config.toJson())
            }
            ctx.startService(intent)

            result.success(true)
        } catch (e: Exception) {
            Log.e(TAG, "Error configuring VPN", e)
            result.error("CONFIG_ERROR", "Failed to configure: ${e.message}", null)
        }
    }

    /**
     * Start observing VPN state changes.
     * All callbacks are sent on the main thread (for Flutter).
     */
    private fun startObservingState() {
        // Observe status changes
        managerScope.launch {
            EnterpriseVpnService.statusFlow.collect { status ->
                withContext(Dispatchers.Main) {
                    Log.d(TAG, "📊 Status: ${status.state}, server=${status.serverIp}")
                    channel?.invokeMethod("onStatusChanged", status.toMap())
                }
            }
        }

        // Observe traffic updates
        managerScope.launch {
            EnterpriseVpnService.trafficFlow.collect { stats ->
                withContext(Dispatchers.Main) {
                    channel?.invokeMethod("onTrafficUpdate", stats.toMap())
                }
            }
        }

        // Observe VPN events
        managerScope.launch {
            EnterpriseVpnService.eventFlow.collect { event ->
                event?.let {
                    withContext(Dispatchers.Main) {
                        Log.i(TAG, "🔥 Event: ${it.type}, message=${it.message}")
                        channel?.invokeMethod("onVpnEvent", it.toMap())

                        // Also send direct state change for reliability
                        when (it.type) {
                            VpnEventType.CONNECTED -> {
                                Log.i(TAG, "✅ Sending vpnStateChanged=CONNECTED")
                                channel?.invokeMethod("vpnStateChanged", "CONNECTED")
                            }
                            VpnEventType.ERROR -> {
                                Log.i(TAG, "❌ Sending vpnStateChanged=ERROR")
                                channel?.invokeMethod("vpnStateChanged", mapOf(
                                    "state" to "ERROR",
                                    "message" to it.message,
                                    "errorCode" to it.data?.get("errorCode")
                                ))
                            }
                            VpnEventType.DISCONNECTED -> {
                                channel?.invokeMethod("vpnStateChanged", "DISCONNECTED")
                            }
                            else -> {}
                        }
                    }
                }
            }
        }
    }

    fun cleanup() {
        channel?.setMethodCallHandler(null)
        pendingResult = null
    }
}
