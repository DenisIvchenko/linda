package com.skycatslab.angelika

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.view.accessibility.AccessibilityManager

/** Check whether our Accessibility service is enabled by the user. */
object AccessibilityGate {
    fun isEnabled(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
            as? AccessibilityManager ?: return false
        return manager.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).any { info ->
            val component = info.resolveInfo.serviceInfo
            component.packageName == context.packageName &&
                component.name == ChatGptUiMonitor::class.java.name
        }
    }
}
