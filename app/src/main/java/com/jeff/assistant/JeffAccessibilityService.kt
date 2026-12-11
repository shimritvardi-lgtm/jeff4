package com.jeff.assistant

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat

class JeffAccessibilityService : AccessibilityService() {

    private var currentPackage: String = ""
    private var lastPowerPressMs: Long = 0L

    private val allowedPackages = mutableSetOf(
        "com.android.settings",
        "com.android.chrome"
    )

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        currentPackage = pkg
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_POWER && event.action == KeyEvent.ACTION_DOWN) {
            val now = System.currentTimeMillis()
            if (now - lastPowerPressMs <= 400L) {
                lastPowerPressMs = 0L
                if (Settings.canDrawOverlays(this)) {
                    val canSee = allowedPackages.contains(currentPackage)
                    val intent = Intent(this, JeffOverlayService::class.java).apply {
                        putExtra("active_package", currentPackage)
                        putExtra("can_see_screen", canSee)
                    }
                    ContextCompat.startForegroundService(this, intent)
                }
                return true
            }
            lastPowerPressMs = now
        }
        return super.onKeyEvent(event)
    }

    override fun onInterrupt() = Unit
}
