package com.freekiosk

import android.content.Context
import android.provider.Settings
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * BootTrace — a durable record of what happened during the kiosk boot sequence.
 *
 * The boot path (BootReceiver -> BootLockActivity -> MainActivity) runs before React Native
 * exists, so it has no way to surface a failure to the operator: if MainActivity never comes up,
 * the device just sits on "Starting kiosk…". Diagnosing that previously required a live `adb
 * logcat` across the boot, which is impossible on a locked-down device where USB/wireless
 * debugging is off in normal mode — and logcat is a RAM ring buffer, so it is gone after the
 * reboot needed to regain access.
 *
 * So this buffers boot events in memory and flushes them to a plain text file under the app's
 * external files dir, which is readable over adb without root:
 *
 *     adb shell cat /sdcard/Android/data/com.freekiosk/files/boot-trace.log
 *
 * The previous boot's trace is kept alongside it as boot-trace.prev.log, so a boot that had to be
 * escaped via a reboot (e.g. into safe mode) is still recoverable afterwards.
 *
 * Writes are best-effort and never throw: at LOCKED_BOOT_COMPLETED external storage may not be
 * mounted yet, so [flush] simply does nothing and the caller retries on the next poll.
 */
object BootTrace {

    private const val FILE_NAME = "boot-trace.log"
    private const val PREV_FILE_NAME = "boot-trace.prev.log"

    /**
     * Secondary sink, independent of external storage. Readable with:
     *
     *     adb shell settings get global freekiosk_boot_trace
     *
     * External storage can be unmounted, or the app-specific directory can end up with wrong
     * ownership, in which case the file sink silently produces nothing. Since capturing a boot
     * failure costs a full reboot cycle on a locked-down device, it is worth writing twice.
     */
    private const val SETTINGS_KEY = "freekiosk_boot_trace"

    /** Keep the settings copy bounded — SettingsProvider rejects oversized values. */
    private const val SETTINGS_MAX_CHARS = 4000

    /** Cap the buffer so a pathological retry loop cannot grow it without bound. */
    private const val MAX_LINES = 1000

    private val lines = mutableListOf<String>()
    private val timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** True once we have rotated the previous boot's file, so we only rotate once per process. */
    private var rotated = false

    /**
     * Record one boot event. Also mirrored to logcat at info level so a live `adb logcat` shows
     * it too when debugging is actually available.
     */
    fun log(tag: String, msg: String) {
        val line = "${timestamp.format(Date())} $tag: $msg"
        synchronized(lines) {
            if (lines.size < MAX_LINES) lines.add(line)
        }
        Log.i(tag, msg)
    }

    /**
     * Best-effort write of everything buffered so far. Safe to call repeatedly and from any
     * thread; callers should call it periodically rather than once, because external storage is
     * typically not available at the moment the earliest events are recorded.
     */
    fun flush(context: Context) {
        val snapshot = synchronized(lines) { lines.toList() }
        val text = snapshot.joinToString(separator = "\n", postfix = "\n")

        writeToSettings(context, text)
        writeToFile(context, text)
    }

    /** Secondary sink. Requires WRITE_SECURE_SETTINGS, which FreeKiosk already holds. */
    private fun writeToSettings(context: Context, text: String) {
        try {
            val trimmed = if (text.length > SETTINGS_MAX_CHARS) {
                // Keep the tail — the most recent events are the interesting ones.
                text.takeLast(SETTINGS_MAX_CHARS)
            } else {
                text
            }
            Settings.Global.putString(context.contentResolver, SETTINGS_KEY, trimmed)
        } catch (e: Exception) {
            Log.w("BootTrace", "settings sink failed: ${e.message}")
        }
    }

    private fun writeToFile(context: Context, text: String) {
        try {
            val dir = context.getExternalFilesDir(null) ?: return
            if (!dir.exists() && !dir.mkdirs()) return

            val target = File(dir, FILE_NAME)

            // Preserve the previous boot's trace exactly once per process, before the first write
            // of this boot overwrites it.
            if (!rotated) {
                rotated = true
                if (target.exists()) {
                    runCatching { target.renameTo(File(dir, PREV_FILE_NAME)) }
                }
            }

            target.writeText(text)
        } catch (e: Exception) {
            // Never let diagnostics break the boot path.
            Log.w("BootTrace", "file sink failed: ${e.message}")
        }
    }
}
