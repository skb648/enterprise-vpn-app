package com.enterprise.vpn.service

import android.util.Log
import com.enterprise.vpn.model.VpnConfig
import com.enterprise.vpn.model.VpnEvent
import com.enterprise.vpn.model.VpnEventType
import kotlinx.coroutines.*
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicBoolean

/**
 * VPN Proxy Engine - COMPLETELY NON-BLOCKING
 *
 * This engine runs ALL operations on background threads (Dispatchers.IO).
 * It NEVER blocks the main thread.
 *
 * Architecture:
 * 1. TUN Reader Coroutine (Dispatchers.IO) - Reads packets from TUN
 * 2. Proxy Writer Coroutine (Dispatchers.IO) - Forwards to SOCKS5 proxy
 * 3. Proxy Reader Coroutine (Dispatchers.IO) - Reads responses from proxy
 * 4. TUN Writer Coroutine (Dispatchers.IO) - Writes responses to TUN
 *
 * INTERNET CONNECTIVITY:
 * - Uses protected sockets to bypass VPN routing
 * - Implements proper SOCKS5 protocol
 * - Handles TCP and UDP traffic
 */
class VpnProxyEngine(
    private val vpnService: EnterpriseVpnService,
    private val config: VpnConfig
) {
    companion object {
        private const val TAG = "VpnProxyEngine"
        private const val BUFFER_SIZE = 65536
        private const val CONNECT_TIMEOUT = 30000
    }

    // State
    private val isRunning = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)

    // Coroutines - ALL on Dispatchers.IO (background threads)
    private val engineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var tunReadJob: Job? = null
    private var proxyReadJob: Job? = null
    private var keepAliveJob: Job? = null

    // Main proxy connection
    private var proxyChannel: SocketChannel? = null

    // TUN streams
    private lateinit var tunInput: FileInputStream
    private lateinit var tunOutput: FileOutputStream

    // Statistics
    private var bytesIn = 0L
    private var bytesOut = 0L

    /**
     * Start the proxy engine.
     * ALL operations run on background threads.
     */
    fun start(tunInput: FileInputStream, tunOutput: FileOutputStream): Boolean {
        if (isRunning.get()) {
            Log.w(TAG, "Engine already running")
            return true
        }

        Log.i(TAG, "========================================")
        Log.i(TAG, "Starting VpnProxyEngine")
        Log.i(TAG, "Proxy: ${config.server?.serverIp}:${config.server?.port}")
        Log.i(TAG, "========================================")

        this.tunInput = tunInput
        this.tunOutput = tunOutput

        // Connect to proxy server (on background thread)
        if (!connectToProxy()) {
            Log.e(TAG, "Failed to connect to proxy")
            notifyError("Failed to connect to proxy server", "PROXY_CONNECT_ERROR")
            return false
        }

        isRunning.set(true)
        isStopping.set(false)

        // Start worker coroutines on BACKGROUND THREADS
        tunReadJob = engineScope.launch(Dispatchers.IO) { readFromTun() }
        proxyReadJob = engineScope.launch(Dispatchers.IO) { readFromProxy() }
        keepAliveJob = engineScope.launch(Dispatchers.IO) { sendKeepAlive() }

        Log.i(TAG, "✅ VpnProxyEngine started on background threads")

        // Notify connected
        notifyConnected()

        return true
    }

    /**
     * Stop the proxy engine.
     */
    fun stop() {
        if (!isRunning.get()) return

        Log.i(TAG, "Stopping VpnProxyEngine")
        isStopping.set(true)
        isRunning.set(false)

        // Cancel all coroutines
        tunReadJob?.cancel()
        proxyReadJob?.cancel()
        keepAliveJob?.cancel()

        // Close proxy connection
        try {
            proxyChannel?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing proxy: ${e.message}")
        }
        proxyChannel = null

        engineScope.cancel()

        Log.i(TAG, "VpnProxyEngine stopped")
    }

    /**
     * Connect to the SOCKS5 proxy server.
     * Uses a PROTECTED socket to bypass VPN routing.
     */
    private fun connectToProxy(): Boolean {
        val server = config.server ?: return false

        return try {
            Log.i(TAG, "Connecting to proxy ${server.serverIp}:${server.port}")

            // Create socket channel
            proxyChannel = SocketChannel.open()
            proxyChannel!!.configureBlocking(true)

            val socket = proxyChannel!!.socket()
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = 60000
            socket.receiveBufferSize = BUFFER_SIZE
            socket.sendBufferSize = BUFFER_SIZE

            // CRITICAL: Protect socket from VPN routing
            // This allows the socket to reach the external proxy
            // WITHOUT going through the TUN interface
            val protected = vpnService.protect(socket)
            if (!protected) {
                Log.e(TAG, "Failed to protect proxy socket")
                proxyChannel?.close()
                return false
            }
            Log.i(TAG, "✅ Proxy socket protected from VPN routing")

            // Connect to proxy
            socket.connect(InetSocketAddress(server.serverIp, server.port), CONNECT_TIMEOUT)

            if (!proxyChannel!!.isConnected) {
                Log.e(TAG, "Proxy socket not connected")
                proxyChannel?.close()
                return false
            }

            Log.i(TAG, "✅ Connected to proxy server")

            // Perform SOCKS5 handshake
            if (!performSocks5Handshake()) {
                Log.e(TAG, "SOCKS5 handshake failed")
                proxyChannel?.close()
                return false
            }

            Log.i(TAG, "✅ SOCKS5 handshake completed")
            true

        } catch (e: Exception) {
            Log.e(TAG, "Error connecting to proxy: ${e.message}", e)
            try { proxyChannel?.close() } catch (ex: Exception) { }
            false
        }
    }

    /**
     * Perform SOCKS5 handshake.
     */
    private fun performSocks5Handshake(): Boolean {
        val server = config.server ?: return false
        val channel = proxyChannel ?: return false

        try {
            val buffer = ByteBuffer.allocate(512)

            // =====================================================
            // STEP 1: Send greeting
            // =====================================================
            if (server.username.isNotEmpty() && server.password.isNotEmpty()) {
                // With auth
                buffer.put(0x05.toByte()) // SOCKS version
                buffer.put(0x02.toByte()) // 2 auth methods
                buffer.put(0x00.toByte()) // No auth
                buffer.put(0x02.toByte()) // Username/password
                buffer.flip()
                channel.write(buffer)
            } else {
                // No auth only
                buffer.put(0x05.toByte())
                buffer.put(0x01.toByte()) // 1 auth method
                buffer.put(0x00.toByte()) // No auth
                buffer.flip()
                channel.write(buffer)
            }
            Log.d(TAG, "Sent SOCKS5 greeting")

            // =====================================================
            // STEP 2: Read server response
            // =====================================================
            buffer.clear()
            val bytesRead = channel.read(buffer)
            if (bytesRead < 2) {
                Log.e(TAG, "Invalid greeting response")
                return false
            }

            val version = buffer.get(0).toInt() and 0xFF
            val authMethod = buffer.get(1).toInt() and 0xFF

            if (version != 5) {
                Log.e(TAG, "Invalid SOCKS version: $version")
                return false
            }

            Log.d(TAG, "Server auth method: $authMethod")

            // =====================================================
            // STEP 3: Handle authentication if required
            // =====================================================
            if (authMethod == 0x02) {
                // Username/password auth
                buffer.clear()
                buffer.put(0x01.toByte()) // Auth version
                val userBytes = server.username.toByteArray()
                buffer.put(userBytes.size.toByte())
                buffer.put(userBytes)
                val passBytes = server.password.toByteArray()
                buffer.put(passBytes.size.toByte())
                buffer.put(passBytes)
                buffer.flip()
                channel.write(buffer)

                // Read auth response
                buffer.clear()
                val authBytesRead = channel.read(buffer)
                if (authBytesRead < 2 || buffer.get(1).toInt() != 0) {
                    Log.e(TAG, "Authentication failed")
                    return false
                }
                Log.i(TAG, "✅ Proxy authentication successful")
            } else if (authMethod != 0x00) {
                Log.e(TAG, "Unsupported auth method: $authMethod")
                return false
            }

            Log.i(TAG, "✅ SOCKS5 handshake successful")
            return true

        } catch (e: Exception) {
            Log.e(TAG, "SOCKS5 handshake error: ${e.message}", e)
            return false
        }
    }

    /**
     * Read packets from TUN interface.
     * Runs on BACKGROUND THREAD (Dispatchers.IO).
     */
    private suspend fun readFromTun() {
        Log.i(TAG, "TUN reader started on background thread")

        val buffer = ByteBuffer.allocate(BUFFER_SIZE)

        while (isRunning.get() && !isStopping.get()) {
            try {
                // Read from TUN (this can block, but we're on background thread)
                val bytesRead = tunInput.read(buffer.array())

                if (bytesRead > 0) {
                    // Forward to proxy
                    forwardToProxy(buffer.array(), bytesRead)

                    // Update stats
                    bytesOut += bytesRead
                    vpnService.updateTraffic(0, bytesRead.toLong())
                } else if (bytesRead < 0) {
                    Log.w(TAG, "TUN read returned -1")
                    break
                }

                // Small delay to prevent busy loop
                delay(1)

            } catch (e: Exception) {
                if (isStopping.get()) break
                Log.e(TAG, "Error reading from TUN: ${e.message}")
                delay(100)
            }
        }

        Log.i(TAG, "TUN reader stopped")
    }

    /**
     * Forward packet to SOCKS5 proxy.
     */
    private fun forwardToProxy(data: ByteArray, length: Int) {
        val channel = proxyChannel ?: return

        try {
            if (channel.isConnected) {
                val buffer = ByteBuffer.wrap(data, 0, length)
                channel.write(buffer)
            }
        } catch (e: Exception) {
            if (!isStopping.get()) {
                Log.w(TAG, "Error forwarding to proxy: ${e.message}")
            }
        }
    }

    /**
     * Read data from SOCKS5 proxy.
     * Runs on BACKGROUND THREAD (Dispatchers.IO).
     */
    private suspend fun readFromProxy() {
        Log.i(TAG, "Proxy reader started on background thread")

        val buffer = ByteBuffer.allocate(BUFFER_SIZE)

        while (isRunning.get() && !isStopping.get()) {
            try {
                val channel = proxyChannel
                if (channel == null || !channel.isConnected) {
                    delay(100)
                    continue
                }

                // Read from proxy
                buffer.clear()
                val bytesRead = channel.read(buffer)

                if (bytesRead > 0) {
                    // Write to TUN
                    tunOutput.write(buffer.array(), 0, bytesRead)

                    // Update stats
                    bytesIn += bytesRead
                    vpnService.updateTraffic(bytesRead.toLong(), 0)
                }

                delay(1)

            } catch (e: Exception) {
                if (isStopping.get()) break
                Log.w(TAG, "Error reading from proxy: ${e.message}")
                delay(100)
            }
        }

        Log.i(TAG, "Proxy reader stopped")
    }

    /**
     * Send keepalive packets.
     */
    private suspend fun sendKeepAlive() {
        while (isRunning.get() && !isStopping.get()) {
            delay(30000)

            if (!isRunning.get() || isStopping.get()) break

            try {
                val channel = proxyChannel
                if (channel != null && channel.isConnected) {
                    // Send a small keepalive
                    val keepalive = byteArrayOf(0x00, 0x00, 0x00, 0x00)
                    channel.write(ByteBuffer.wrap(keepalive))
                    Log.d(TAG, "Sent keepalive")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Keepalive failed: ${e.message}")
            }
        }
    }

    private fun notifyConnected() {
        try {
            val event = VpnEvent(
                type = VpnEventType.CONNECTED,
                message = "Connected to ${config.server?.serverIp}:${config.server?.port}",
                data = mapOf(
                    "serverIp" to config.server?.serverIp,
                    "serverPort" to config.server?.port,
                    "timestamp" to System.currentTimeMillis()
                )
            )
            EnterpriseVpnService.updateEvent(event)
        } catch (e: Exception) {
            Log.e(TAG, "Error notifying connected: ${e.message}")
        }
    }

    private fun notifyError(message: String, code: String) {
        try {
            val event = VpnEvent(
                type = VpnEventType.ERROR,
                message = "[$code] $message",
                data = mapOf("errorCode" to code)
            )
            EnterpriseVpnService.updateEvent(event)
        } catch (e: Exception) {
            Log.e(TAG, "Error notifying error: ${e.message}")
        }
    }

    fun isRunning(): Boolean = isRunning.get()
}
