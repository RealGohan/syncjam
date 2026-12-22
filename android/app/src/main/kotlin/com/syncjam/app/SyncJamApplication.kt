package com.syncjam.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Installs a lightweight crash recorder so any startup or ROM-specific crash on user devices
 * can be inspected and copied right inside the app without needing adb logcat.
 */
class SyncJamApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        if (isCrashProcess()) return

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val report = formatReport(thread, throwable)
            runCatching {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_CRASH, report)
                    .commit()
            }
            val launchedCrashScreen = runCatching {
                val intent = Intent(this, CrashReportActivity::class.java).apply {
                    putExtra(CrashReportActivity.EXTRA_CRASH_TEXT, report)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                startActivity(intent)
                true
            }.getOrDefault(false)

            if (launchedCrashScreen) {
                runCatching { Thread.sleep(250) }
                Process.killProcess(Process.myPid())
            } else {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun isCrashProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            val pid = Process.myPid()
            val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager
            am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName.orEmpty()
        }
        return processName.endsWith(":crash")
    }

    private fun formatReport(thread: Thread, throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val stack = sw.toString().lines().take(35).joinToString("\n")
        return buildString {
            appendLine("SyncJam Crash Report")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Thread: ${thread.name}")
            appendLine("---")
            append(stack)
        }
    }

    companion object {
        private const val PREFS_NAME = "syncjam_crash_prefs"
        private const val KEY_LAST_CRASH = "last_crash_report"

        fun consumeLastCrash(context: Context): String? {
            val prefs = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val saved = prefs.getString(KEY_LAST_CRASH, null) ?: return null
            prefs.edit().remove(KEY_LAST_CRASH).apply()
            return saved
        }
    }
}
