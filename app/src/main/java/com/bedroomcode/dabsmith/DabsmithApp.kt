package com.bedroomcode.dabsmith

import android.app.Application
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/** Saves any crash to a file so the app can show it on next launch. */
class DabsmithApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                File(filesDir, CRASH_FILE).writeText(
                    "Dabsmith ${packageManager.getPackageInfo(packageName, 0).versionName} · " +
                        "Android ${Build.VERSION.RELEASE} · ${Build.MODEL}\nThread: ${thread.name}\n\n$sw"
                )
            } catch (_: Throwable) {}
            previous?.uncaughtException(thread, e)
        }
    }
    companion object { const val CRASH_FILE = "last_crash.txt" }
}
