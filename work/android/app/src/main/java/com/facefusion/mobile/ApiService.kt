package com.facefusion.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Main-process Foreground Service listening on port 8760 and proxying NPU inference
 * requests to [NpuWorkerService] (`android:process=":npu"`, loopback port 8761).
 *
 * This process NEVER loads `libffnative.so` or QNN, so it stays alive permanently on
 * Android 13 / ColorOS 13 without restarting or triggering `START_STICKY` backoff.
 * `POST /restart`, `POST /unload`, and `POST /reset` cleanly terminate only the `:npu`
 * child process so the next job starts with a 100% fresh Hexagon NPU / FastRPC session.
 */
class ApiService : Service() {

    private var proxySocket: ServerSocket? = null
    private val proxyRunning = AtomicBoolean(false)
    private val proxyWorkers = Executors.newFixedThreadPool(4)

    private val workerLock = Any()
    @Volatile private var workerConn: ServiceConnection? = null
    @Volatile private var workerConnected = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RESET) {
            Thread({
                killNpuWorker()
                appendLog("manual reset: :npu worker terminated")
            }, "ff-manual-reset").start()
            return START_NOT_STICKY
        }
        if (proxyRunning.get()) return START_NOT_STICKY

        val lan = if (intent != null && intent.hasExtra(EXTRA_LAN)) {
            intent.getBooleanExtra(EXTRA_LAN, true)
        } else {
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("lan", true)
        }
        createChannel()
        startForeground(NOTIF_ID, notification("Starting..."))

        try {
            val addr = if (lan) InetAddress.getByName("0.0.0.0")
                       else InetAddress.getByName("127.0.0.1")
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(addr, ApiServer.PORT), 16)
            proxySocket = s
            proxyRunning.set(true)
            Thread({ acceptLoop(s) }, "ffproxy-accept").apply { isDaemon = true }.start()
        } catch (e: Exception) {
            appendLog("could not start: " + e.message)
            error = e.message
            running = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        error = null
        allowLan = lan
        address = if (lan) ApiServer.lanUrl(applicationContext)
                  else "http://127.0.0.1:" + ApiServer.PORT
        running = true
        appendLog("API proxy listening on $address (isolated :npu worker)")
        notify(notification(address))
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        proxyRunning.set(false)
        runCatching { proxySocket?.close() }
        proxySocket = null
        proxyWorkers.shutdownNow()
        killNpuWorker()
        running = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun appendLog(line: String) {
        log = (log + line + "\n").takeLast(4000)
        android.util.Log.i("ffapi", line)
    }

    private fun isWorkerPortOpen(): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", NpuWorkerService.WORKER_PORT), 200)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun killNpuWorker() {
        synchronized(workerLock) {
            // Ask :npu to stop socket, release NativePipe, and kill its own PID.
            if (isWorkerPortOpen()) {
                runCatching {
                    Socket().use { s ->
                        s.soTimeout = 1500
                        s.connect(InetSocketAddress("127.0.0.1", NpuWorkerService.WORKER_PORT), 500)
                        val out = s.getOutputStream()
                        out.write("POST /restart HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        s.getInputStream().read()
                    }
                }
            }
            val conn = workerConn
            workerConn = null
            workerConnected = false
            if (conn != null) {
                runCatching { unbindService(conn) }
            }
            // Wait briefly for :npu to actually exit so the port is free for the next bind.
            val deadline = System.currentTimeMillis() + 2000L
            while (System.currentTimeMillis() < deadline && isWorkerPortOpen()) {
                runCatching { Thread.sleep(60) }
            }
        }
    }

    private fun ensureWorkerReady(): Boolean {
        synchronized(workerLock) {
            if (workerConnected && isWorkerPortOpen()) return true

            // Clean up any stale binding first
            workerConn?.let { c -> runCatching { unbindService(c) } }
            workerConn = null
            workerConnected = false

            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    workerConnected = true
                }
                override fun onServiceDisconnected(name: ComponentName?) {
                    workerConnected = false
                }
            }
            val intent = Intent(applicationContext, NpuWorkerService::class.java)
            val ok = bindService(intent, conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
            if (!ok) {
                appendLog("npu worker bindService returned false")
                return false
            }
            workerConn = conn

            val deadline = System.currentTimeMillis() + 8000L
            while (System.currentTimeMillis() < deadline) {
                if (isWorkerPortOpen()) {
                    appendLog("npu worker ready (fresh :npu process)")
                    return true
                }
                runCatching { Thread.sleep(100) }
            }
            appendLog("npu worker timed out waiting for port ${NpuWorkerService.WORKER_PORT}")
            return false
        }
    }

    private fun acceptLoop(serverSocket: ServerSocket) {
        while (proxyRunning.get()) {
            val client = try {
                serverSocket.accept()
            } catch (_: Exception) {
                break
            }
            proxyWorkers.execute {
                try {
                    handleClient(client)
                } catch (e: Exception) {
                    android.util.Log.w("ffapi", "proxy client error: ${e.message}")
                } finally {
                    runCatching { client.close() }
                }
            }
        }
    }

    private fun readAsciiLine(inp: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = inp.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                val arr = buf.toByteArray()
                val len = if (arr.isNotEmpty() && arr[arr.size - 1] == '\r'.code.toByte()) arr.size - 1 else arr.size
                return String(arr, 0, len, Charsets.ISO_8859_1)
            }
            buf.write(b)
            if (buf.size() > 16384) return null
        }
    }

    private fun writeJsonResponse(out: OutputStream, status: Int, reason: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    private fun drainBytes(inp: BufferedInputStream, count: Long) {
        if (count <= 0L) return
        val buf = ByteArray(8192)
        var rem = count
        while (rem > 0L) {
            val n = inp.read(buf, 0, minOf(rem, buf.size.toLong()).toInt())
            if (n <= 0) break
            rem -= n
        }
    }

    private fun handleClient(client: Socket) {
        client.soTimeout = 360_000
        val inp = BufferedInputStream(client.getInputStream(), 65536)
        val out = client.getOutputStream()

        val reqLine = readAsciiLine(inp) ?: return
        val parts = reqLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0].uppercase(Locale.US)
        val rawTarget = parts[1]
        val path = rawTarget.substringBefore('?')

        val headers = ArrayList<Pair<String, String>>()
        var contentLength = 0L
        var expectContinue = false
        while (true) {
            val line = readAsciiLine(inp) ?: return
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim()
                val v = line.substring(colon + 1).trim()
                headers.add(k to v)
                if (k.equals("Content-Length", ignoreCase = true)) {
                    contentLength = v.toLongOrNull() ?: 0L
                } else if (k.equals("Expect", ignoreCase = true) && v.contains("100-continue", ignoreCase = true)) {
                    expectContinue = true
                }
            }
        }

        if (expectContinue) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }

        // Handle health and lifecycle endpoints directly in the main process without waking :npu
        if (method == "GET" && path == "/health") {
            val alive = isWorkerPortOpen()
            writeJsonResponse(out, 200, "OK", "{\"ok\":true,\"worker\":\"npu-isolated\",\"npu_alive\":$alive}")
            return
        }
        if (method == "POST" && (path == "/restart" || path == "/unload" || path == "/reset")) {
            drainBytes(inp, contentLength)
            killNpuWorker()
            appendLog("api $path: :npu worker terminated (clean QNN/NPU state)")
            writeJsonResponse(out, 200, "OK", "{\"ok\":true,\"npu_reset\":true}")
            return
        }

        // Proxy inference request to :npu worker
        val t0 = System.currentTimeMillis()
        if (!ensureWorkerReady()) {
            drainBytes(inp, contentLength)
            writeJsonResponse(out, 503, "Service Unavailable", "{\"error\":\"npu worker failed to start\"}")
            return
        }

        Socket().use { worker ->
            worker.soTimeout = 360_000
            worker.connect(InetSocketAddress("127.0.0.1", NpuWorkerService.WORKER_PORT), 5000)
            val wOut = worker.getOutputStream()
            val wIn = worker.getInputStream()

            val sb = StringBuilder(256)
            sb.append(reqLine).append("\r\n")
            for ((k, v) in headers) {
                if (k.equals("Connection", ignoreCase = true) || k.equals("Expect", ignoreCase = true)) continue
                sb.append(k).append(": ").append(v).append("\r\n")
            }
            sb.append("Connection: close\r\n\r\n")
            wOut.write(sb.toString().toByteArray(Charsets.ISO_8859_1))

            if (contentLength > 0L) {
                val buf = ByteArray(65536)
                var rem = contentLength
                while (rem > 0L) {
                    val toRead = minOf(rem, buf.size.toLong()).toInt()
                    val n = inp.read(buf, 0, toRead)
                    if (n <= 0) break
                    wOut.write(buf, 0, n)
                    rem -= n
                }
            }
            wOut.flush()

            val rBuf = ByteArray(65536)
            var totalResp = 0L
            while (true) {
                val n = wIn.read(rBuf)
                if (n <= 0) break
                out.write(rBuf, 0, n)
                totalResp += n
            }
            out.flush()
            val dt = (System.currentTimeMillis() - t0) / 1000.0
            appendLog(String.format(Locale.US, "api %s %s -> %d B (%.1fs)", method, path, totalResp, dt))
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ApiService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val reset = PendingIntent.getService(
            this, 2, Intent(this, ApiService::class.java).setAction(ACTION_RESET),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("FaceFusion API is running")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Reset", reset).build())
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun notify(n: Notification) =
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val ch = NotificationChannel(CHANNEL, "Remote API",
                                     NotificationManager.IMPORTANCE_LOW)
        ch.description = "Shown while this phone is serving swaps over HTTP"
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    companion object {
        private const val CHANNEL = "api_server"
        private const val NOTIF_ID = 1002
        private const val ACTION_STOP = "com.facefusion.mobile.STOP_API"
        private const val ACTION_RESET = "com.facefusion.mobile.RESET_API"
        private const val EXTRA_LAN = "lan"
        private const val PREFS = "ffapi"

        var running by mutableStateOf(false); private set
        var address by mutableStateOf(""); private set
        var allowLan by mutableStateOf(false); private set
        var error by mutableStateOf<String?>(null); private set
        var log by mutableStateOf(""); private set

        fun restore(ctx: Context) {
            allowLan = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("lan", false)
        }

        fun setLan(ctx: Context, lan: Boolean) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("lan", lan).apply()
            allowLan = lan
        }

        fun start(ctx: Context, lan: Boolean, remember: Boolean = true) {
            if (remember) ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("lan", lan).apply()
            ctx.startForegroundService(
                Intent(ctx, ApiService::class.java).putExtra(EXTRA_LAN, lan))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, ApiService::class.java).setAction(ACTION_STOP))
        }
    }
}
