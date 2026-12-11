package com.tuc.app

import android.app.Application
import java.io.File

class TucApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { crashFile().writeText(error.stackTraceToString()) }
            previous?.uncaughtException(thread, error)
        }
    }

    fun crashFile() = File(filesDir, CRASH_FILE)

    companion object {
        private const val CRASH_FILE = "last_crash.txt"
    }
}
