package com.example.hotspotwalkietalkie

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat

class PttAccessibilityService : AccessibilityService() {

    private var isVolumePttActive = false

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not needed; we only intercept hardware Volume Up key events.
    }

    override fun onInterrupt() {
        releasePttIfActive()
    }

    override fun onDestroy() {
        releasePttIfActive()
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null || event.keyCode != KeyEvent.KEYCODE_VOLUME_UP) {
            return super.onKeyEvent(event)
        }

        if (!WalkieTalkieService.isRunning) {
            if (isVolumePttActive) {
                releasePttIfActive()
            }
            return false
        }

        val hasMicPermission = Build.VERSION.SDK_INT < 23 ||
            ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

        if (!hasMicPermission) {
            return false
        }

        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0 && !isVolumePttActive) {
                    isVolumePttActive = true
                    sendServiceAction(WalkieTalkieService.ACTION_PTT_DOWN)
                }
                true
            }

            KeyEvent.ACTION_UP -> {
                releasePttIfActive()
                true
            }

            else -> true
        }
    }

    private fun releasePttIfActive() {
        if (!isVolumePttActive) return
        isVolumePttActive = false
        sendServiceAction(WalkieTalkieService.ACTION_PTT_UP)
    }

    private fun sendServiceAction(actionName: String) {
        val intent = Intent(this, WalkieTalkieService::class.java).apply {
            action = actionName
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
        }
    }
}
