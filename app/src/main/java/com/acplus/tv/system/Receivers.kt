package com.acplus.tv.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * ContextCompat.registerReceiver, but not ending Aerial where a firmware loses the permission
 * AndroidX stands in for RECEIVER_NOT_EXPORTED with before Android 13.
 */
object Receivers {
    fun register(context: Context, receiver: BroadcastReceiver, filter: IntentFilter, flags: Int): Intent? = try {
        ContextCompat.registerReceiver(context, receiver, filter, flags)
    } catch (e: SecurityException) {
        if (Build.VERSION.SDK_INT >= 33) throw e
        Log.w("AerialReceivers", "receiver permission missing; registered without it", e)
        if (!loggedMissing) {
            loggedMissing = true
            DiagLog.i("receivers: ${e.message}; registered without it")
        }
        @Suppress("UnspecifiedRegisterReceiverFlag")
        context.registerReceiver(receiver, filter)
    }

    @Volatile private var loggedMissing = false
}
