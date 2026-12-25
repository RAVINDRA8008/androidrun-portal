package com.mobilerun.portal.aagna.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.util.Locale

enum class OemVendor {
    XIAOMI,
    ONEPLUS,
    OPPO_REALME,
    VIVO,
    SAMSUNG,
    OTHER
}

data class OemGuide(
    val vendor: OemVendor,
    val title: String,
    val steps: List<String>,
    val restrictedSettingsSteps: List<String>
)

/**
 * Provides device-specific background survival guidance and Android 13-15
 * restricted-settings recovery instructions for Accessibility + voice services.
 */
object OemSurvivalHelper {

    private val RESTRICTED_SETTINGS_STEPS = listOf(
        "1. Open App Info (tap 'Open App Details' below) for Aagna Voice.",
        "2. Tap the three-dot menu (⋮) in the top-right corner and select 'Allow restricted settings'.",
        "3. Return to Accessibility Settings and enable Mobilerun Accessibility Service."
    )

    fun detectVendor(
        manufacturer: String = Build.MANUFACTURER,
        brand: String = Build.BRAND
    ): OemVendor {
        val combined = "$manufacturer $brand".lowercase(Locale.ROOT)
        return when {
            combined.contains("xiaomi") || combined.contains("redmi") || combined.contains("poco") -> OemVendor.XIAOMI
            combined.contains("oneplus") -> OemVendor.ONEPLUS
            combined.contains("oppo") || combined.contains("realme") -> OemVendor.OPPO_REALME
            combined.contains("vivo") || combined.contains("iqoo") -> OemVendor.VIVO
            combined.contains("samsung") -> OemVendor.SAMSUNG
            else -> OemVendor.OTHER
        }
    }

    fun getGuide(vendor: OemVendor = detectVendor()): OemGuide {
        return when (vendor) {
            OemVendor.XIAOMI -> OemGuide(
                vendor = vendor,
                title = "Xiaomi / Redmi / POCO (HyperOS / MIUI)",
                steps = listOf(
                    "Enable Autostart: Settings → Apps → Permissions → Background autostart → Aagna Voice ON.",
                    "Set Battery Saver to 'No restrictions': App Info → Battery saver → No restrictions.",
                    "Lock Aagna Voice in Recents (long-press the app card → tap the padlock icon).",
                    "Disable 'Pause app activity if unused' inside App Info."
                ),
                restrictedSettingsSteps = RESTRICTED_SETTINGS_STEPS
            )

            OemVendor.ONEPLUS -> OemGuide(
                vendor = vendor,
                title = "OnePlus (OxygenOS)",
                steps = listOf(
                    "Set Battery usage to 'Allow background activity' and disable 'Optimize battery use'.",
                    "Turn ON Auto-launch: Settings → Apps → Auto-launch → Aagna Voice ON.",
                    "Lock Aagna Voice in the Recents switcher so Pocket Mode is not killed.",
                    "Turn OFF Sleep Standby Optimization if you use overnight voice triggers."
                ),
                restrictedSettingsSteps = RESTRICTED_SETTINGS_STEPS
            )

            OemVendor.OPPO_REALME -> OemGuide(
                vendor = vendor,
                title = "OPPO / Realme (ColorOS / Realme UI)",
                steps = listOf(
                    "App Info → Battery usage → enable 'Allow foreground activity' and 'Allow background activity'.",
                    "Enable 'Allow auto-launch' in App Info → Battery usage (or App Management).",
                    "Lock Aagna Voice in Recents (swipe down on card or tap ⋮ → Lock).",
                    "Turn OFF 'Pause app activity if unused'."
                ),
                restrictedSettingsSteps = RESTRICTED_SETTINGS_STEPS
            )

            OemVendor.VIVO -> OemGuide(
                vendor = vendor,
                title = "Vivo / iQOO (FuntouchOS / OriginOS)",
                steps = listOf(
                    "Settings → Battery → Background power consumption management → Aagna Voice → High background power usage.",
                    "Enable Autostart: Settings → Apps → Autostart → Aagna Voice ON.",
                    "Lock Aagna Voice in Recents to prevent aggressive RAM cleanup."
                ),
                restrictedSettingsSteps = RESTRICTED_SETTINGS_STEPS
            )

            OemVendor.SAMSUNG -> OemGuide(
                vendor = vendor,
                title = "Samsung (OneUI)",
                steps = listOf(
                    "App Info → Battery → select 'Unrestricted'.",
                    "Settings → Device care → Battery → Background usage limits → add Aagna Voice to 'Never sleeping apps'.",
                    "Disable 'Remove permissions if app is unused' inside App Info."
                ),
                restrictedSettingsSteps = RESTRICTED_SETTINGS_STEPS
            )

            OemVendor.OTHER -> OemGuide(
                vendor = vendor,
                title = "Android Background Survival Setup",
                steps = listOf(
                    "App Info → App battery usage → select 'Unrestricted' (disable battery optimization).",
                    "Disable 'Pause app activity if unused' inside App Info.",
                    "Ensure Microphone and Notifications permissions remain allowed."
                ),
                restrictedSettingsSteps = RESTRICTED_SETTINGS_STEPS
            )
        }
    }

    fun openAppDetailsSettings(context: Context) {
        runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun openBatteryOptimizationSettings(context: Context) {
        runCatching {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
