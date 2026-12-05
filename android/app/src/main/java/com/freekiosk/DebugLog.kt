package com.freekiosk

import android.util.Log

object DebugLog {
    private val DEBUG = BuildConfig.DEBUG

    fun d(tag: String, msg: String) {
        if (DEBUG) Log.d(tag, msg)
    }

    fun e(tag: String, msg: String) {
        if (DEBUG) Log.e(tag, msg)
    }

    fun i(tag: String, msg: String) {
        if (DEBUG) Log.i(tag, msg)
    }

    fun w(tag: String, msg: String) {
        if (DEBUG) Log.w(tag, msg)
    }

    /**
     * Always logged, including in release builds. Reserved for the small number of events that
     * must stay diagnosable in production — currently the boot-lock path, which runs before
     * React Native exists and therefore has no other way to report what it is doing. Using [d]
     * there meant a stuck boot produced literally no logcat output in a release APK.
     */
    fun always(tag: String, msg: String) {
        Log.i(tag, msg)
    }

    // Always log errors in production but without sensitive details
    fun errorProduction(tag: String, msg: String) {
        // Temporairement: toujours afficher le message complet pour debug
        Log.e(tag, msg)
    }
}
