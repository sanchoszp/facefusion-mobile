package com.facefusion.mobile

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/**
 * Isolated `:npu` worker process hosting [ApiServer] on loopback port [WORKER_PORT].
 *
 * Because QNN/Hexagon FastRPC (`g_be` in `libffnative.so`) is process-global and can go
 * stale (`err 1007`), running inference here lets [ApiService] (in the main foreground
 * process) stay alive continuously while killing and respawning only this `:npu` process
 * between jobs — completely avoiding Android 13 / ColorOS 13 `START_STICKY` backoff and
 * background ForegroundService start restrictions.
 */
class NpuWorkerService : Service() {

    private val binder = Binder()
    private var server: ApiServer? = null

    override fun onBind(intent: Intent?): IBinder {
        synchronized(this) {
            if (server == null) {
                val s = ApiServer(
                    ctx = applicationContext,
                    allowLan = false,
                    log = { line -> android.util.Log.i("ffnpu", line) },
                    bindPort = WORKER_PORT,
                )
                s.start()
                server = s
                activeServer = s
            }
        }
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        killSelfSoon(delayMs = 50L)
        return false
    }

    override fun onDestroy() {
        runCatching { server?.stop() }
        server = null
        activeServer = null
        super.onDestroy()
        killSelfSoon(delayMs = 50L)
    }

    companion object {
        const val WORKER_PORT = 8761
        @Volatile var activeServer: ApiServer? = null

        fun killSelfSoon(delayMs: Long = 150L) {
            Thread({
                runCatching { Thread.sleep(delayMs) }
                runCatching { activeServer?.stop() }
                activeServer = null
                runCatching { NativePipe.release() }
                runCatching { Thread.sleep(80) }
                android.os.Process.killProcess(android.os.Process.myPid())
            }, "ff-npu-exit").apply { isDaemon = false }.start()
        }
    }
}
