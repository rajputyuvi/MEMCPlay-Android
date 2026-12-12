package com.memcplay.app.data

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.memcplay.app.memc.DeviceProfile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps a readable report of the app's last crash so it can be shared from Settings.
 *
 * Kotlin/Java crashes are written by an uncaught-exception handler. Crashes inside native code
 * (RIFE/ncnn, libVLC) can't be caught that way, so on Android 11+ the system's record of how the
 * app last ended is read instead (with the tombstone's text on Android 12+).
 */
object CrashReports {
    private const val FILE = "last_crash.txt"
    @Volatile private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val text = header(app, System.currentTimeMillis(), "App crash (Kotlin) on thread ${thread.name}") +
                    error.stackTraceToString().take(20_000)
                File(app.filesDir, FILE).writeText(text)
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The newest report (Kotlin crash file or system record), or null when there is none. */
    fun latest(context: Context): Report? {
        val own = File(context.filesDir, FILE).takeIf { it.exists() }?.let { Report(it.lastModified(), it.readText()) }
        val system = systemReport(context)
        return listOfNotNull(own, system).maxByOrNull { it.time }
    }

    fun clear(context: Context) {
        File(context.filesDir, FILE).delete()
        context.getSharedPreferences("crash", Context.MODE_PRIVATE).edit()
            .putLong("clearedAt", System.currentTimeMillis()).apply()
    }

    class Report(val time: Long, val text: String) {
        val summary: String get() = text.lineSequence().drop(4).firstOrNull { it.isNotBlank() }?.take(120) ?: "Crash"
        val whenText: String get() = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date(time))
    }

    private fun systemReport(context: Context): Report? {
        if (Build.VERSION.SDK_INT < 30) return null
        val cleared = context.getSharedPreferences("crash", Context.MODE_PRIVATE).getLong("clearedAt", 0L)
        val am = context.getSystemService(ActivityManager::class.java) ?: return null
        val info = runCatching { am.getHistoricalProcessExitReasons(context.packageName, 0, 5) }.getOrNull() ?: return null
        val crash = info.firstOrNull {
            it.timestamp > cleared && it.reason in setOf(
                ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_CRASH,
                ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_LOW_MEMORY,
            )
        } ?: return null
        val kind = when (crash.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash (RIFE/ncnn, VLC or GPU driver)"
            ApplicationExitInfo.REASON_CRASH -> "App crash"
            ApplicationExitInfo.REASON_ANR -> "App not responding"
            else -> "Closed by Android: low memory"
        }
        val body = StringBuilder()
        body.append("Process: ").append(crash.processName).append('\n')
        body.append("Description: ").append(crash.description ?: "-").append('\n')
        body.append("Memory (PSS): ").append(crash.pss / 1024).append(" MB\n\n")
        val trace = runCatching { crash.traceInputStream?.use { it.readBytes() } }.getOrNull()
        if (trace != null) {
            body.append(
                if (crash.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) readableStrings(trace)
                else String(trace).take(30_000),
            )
        }
        return Report(crash.timestamp, header(context, crash.timestamp, kind) + body)
    }

    /** The tombstone is binary (protobuf); its text pieces (function and library names) are what matter. */
    private fun readableStrings(bytes: ByteArray): String {
        val out = StringBuilder()
        val cur = StringBuilder()
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E) cur.append(c.toChar()) else {
                if (cur.length >= 5) out.append(cur).append('\n')
                cur.setLength(0)
            }
            if (out.length > 30_000) break
        }
        return out.toString()
    }

    private fun header(context: Context, time: Long, kind: String): String {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(time))
        return "MEMC Play $version crash report\n${DeviceProfile.summary}\n$date\n\n$kind\n"
    }
}
