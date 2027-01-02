package com.acplus.tv.voice

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Standard Android TV default digital assistant integration (API 23+):
 * Lets the remote's Microphone / Voice / Assist button invoke or barge-in to AC+ Voice Assistant
 * from ANY app without enabling Accessibility key filtering (preserving smooth long-press volume).
 */
@RequiresApi(Build.VERSION_CODES.M)
class VoiceAssistService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        Log.i(TAG, "VoiceAssistService ready")
    }

    companion object {
        private const val TAG = "VoiceAssist"
    }
}

@RequiresApi(Build.VERSION_CODES.M)
class VoiceAssistSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        ACPlusVoiceInteractionSession(this)
}

@RequiresApi(Build.VERSION_CODES.M)
private class ACPlusVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    override fun onCreate() {
        super.onCreate()
        // Never create or attach a blank system assistant window; AC+ renders its own overlay.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) setUiEnabled(false)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        VoiceAssistant.onAssistKeyPressed(context.applicationContext)
        hide()
    }
}

/**
 * Required by Android's VoiceInteractionServiceInfo (android:recognitionService).
 * Without a valid RecognitionService declared in voice_interaction_service.xml, Android marks
 * the VoiceInteractionService invalid and SystemUI crashes with NPE on Mic button press.
 */
class VoiceRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        runCatching { listener?.error(SpeechRecognizer.ERROR_CLIENT) }
    }

    override fun onCancel(listener: Callback?) = Unit

    override fun onStopListening(listener: Callback?) = Unit
}

/**
 * Fallback Activity for ACTION_ASSIST / ACTION_SEARCH_LONG_PRESS when the system dispatches
 * the voice button via Activity intent instead of VoiceInteractionService.
 */
class VoiceAssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VoiceAssistant.onAssistKeyPressed(applicationContext)
        finish()
    }
}
