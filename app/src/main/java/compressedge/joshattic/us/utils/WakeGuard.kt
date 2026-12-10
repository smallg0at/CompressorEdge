package compressedge.joshattic.us.utils

import android.content.Context
import android.os.PowerManager

/**
 * Keeps the CPU awake while a compression runs.
 *
 * Without this, a screen-off encode on some OEM builds (observed on HyperOS /
 * Snapdragon 8 Elite) stalls after a few megabytes: the codec buffers stop being
 * drained once the device suspends, and the encode only resumes when the screen
 * is turned back on. A partial wakelock keeps the CPU (and the codec callbacks)
 * running; it does not keep the display on.
 */
object WakeGuard {
    private const val TAG = "CompressorEdge:compression"
    private const val DEFAULT_TIMEOUT_MS = 3 * 60 * 60 * 1000L

    private var lock: PowerManager.WakeLock? = null

    @Synchronized
    fun acquire(context: Context, timeoutMs: Long = DEFAULT_TIMEOUT_MS) {
        if (lock?.isHeld == true) return
        val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG).apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }

    @Synchronized
    fun release() {
        lock?.let { if (it.isHeld) it.release() }
        lock = null
    }
}
