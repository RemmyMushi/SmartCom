package com.smartcomm.app

import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.widget.Toast

object DeviceSetupGuard {
    private const val PKG_GOOGLE_MESSAGES = "com.google.android.apps.messaging"
    private const val PKG_GOOGLE_DRIVE = "com.google.android.apps.docs"

    fun isDefaultSmsApp(context: Context): Boolean {
        return try {
            val roleHeld = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_SMS) == true
            } else {
                false
            }
            val legacyDefault = Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
            roleHeld || legacyDefault
        } catch (_: Exception) {
            false
        }
    }

    fun isDefaultDialerApp(context: Context): Boolean {
        return try {
            val roleHeld = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_DIALER) == true
            } else {
                false
            }
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            val legacyDefault = telecom?.defaultDialerPackage == context.packageName
            roleHeld || legacyDefault
        } catch (_: Exception) {
            false
        }
    }

    fun isBatteryUnrestricted(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        } catch (_: Exception) {
            false
        }
    }

    fun isXiaomiDevice(): Boolean {
        val m = Build.MANUFACTURER.orEmpty().lowercase()
        val b = Build.BRAND.orEmpty().lowercase()
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ||
            b.contains("xiaomi") || b.contains("redmi") || b.contains("poco")
    }

    fun isPackageInstalled(context: Context, pkg: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun isGoogleMessagesInstalled(context: Context): Boolean =
        isPackageInstalled(context, PKG_GOOGLE_MESSAGES)

    fun isGoogleDriveInstalled(context: Context): Boolean =
        isPackageInstalled(context, PKG_GOOGLE_DRIVE)

    fun isRunningInParallel(context: Context): Boolean =
        !isDefaultSmsApp(context) || !isDefaultDialerApp(context)

    fun openSystemDefaultApps(activity: Activity) {
        val intents = listOf(
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (i in intents) {
            try {
                activity.startActivity(i)
                Toast.makeText(
                    activity,
                    "Set Dial (Phone) and Messaging (SMS) directly to SmartComm",
                    Toast.LENGTH_LONG
                ).show()
                return
            } catch (_: Exception) {
            }
        }
    }

    fun openXiaomiAutostart(activity: Activity) {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            ),
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartDetailManagementActivity"
                )
            )
        )
        for (i in candidates) {
            try {
                activity.startActivity(i)
                Toast.makeText(
                    activity,
                    "Find SmartComm and turn Background Autostart ON",
                    Toast.LENGTH_LONG
                ).show()
                return
            } catch (_: Exception) {
            }
        }
        openAppDetails(activity, "Enable Autostart inside SmartComm App Info")
    }

    fun openXiaomiOtherPermissions(activity: Activity) {
        val candidates = listOf(
            Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                setClassName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.permissions.PermissionsEditorActivity"
                )
                putExtra("extra_pkgname", activity.packageName)
            },
            Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                putExtra("extra_pkgname", activity.packageName)
            }
        )
        for (i in candidates) {
            try {
                activity.startActivity(i)
                Toast.makeText(
                    activity,
                    "Set 'Show on Lock screen' and 'Display pop-up windows while running in background' to Always Allow",
                    Toast.LENGTH_LONG
                ).show()
                return
            } catch (_: Exception) {
            }
        }
        openAppDetails(activity, "Open Other permissions and allow Lock screen & Background pop-ups")
    }

    fun requestIgnoreBatteryOptimizations(activity: Activity) {
        if (isBatteryUnrestricted(activity)) {
            Toast.makeText(activity, "Battery is already set to Unrestricted / No restrictions", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val i = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(i)
            return
        } catch (_: Exception) {
        }
        try {
            activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            Toast.makeText(activity, "Set SmartComm Battery Saver to 'No restrictions'", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            openAppDetails(activity, "Tap Battery saver -> No restrictions")
        }
    }

    fun openGoogleMessagesToDisableRcs(activity: Activity) {
        try {
            val launch = activity.packageManager.getLaunchIntentForPackage(PKG_GOOGLE_MESSAGES)
            if (launch != null) {
                activity.startActivity(launch)
                Toast.makeText(
                    activity,
                    "Tap your profile icon -> Messages settings -> RCS chats -> Turn OFF",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        } catch (_: Exception) {
        }
        Toast.makeText(activity, "Google Messages is not installed on this phone", Toast.LENGTH_SHORT).show()
    }

    fun openGoogleMessagesNotifications(activity: Activity) {
        try {
            val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, PKG_GOOGLE_MESSAGES)
            }
            activity.startActivity(i)
            Toast.makeText(
                activity,
                "Turn OFF 'Show notifications' so Google Messages never duplicates SmartComm alerts",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Exception) {
            try {
                val info = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$PKG_GOOGLE_MESSAGES")
                )
                activity.startActivity(info)
            } catch (_: Exception) {
            }
        }
    }

    fun openAppDetails(activity: Activity, hint: String = "Check SmartComm permissions and Allow restricted settings if needed") {
        try {
            val i = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(i)
            Toast.makeText(activity, hint, Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
        }
    }

    fun showFixParallelModeDialog(
        activity: Activity,
        onRequestSmsRole: () -> Unit,
        onRequestDialerRole: () -> Unit
    ) {
        val smsOk = isDefaultSmsApp(activity)
        val phoneOk = isDefaultDialerApp(activity)
        val batteryOk = isBatteryUnrestricted(activity)
        val isXiaomi = isXiaomiDevice()
        val hasGMsg = isGoogleMessagesInstalled(activity)

        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        labels.add("${if (phoneOk) "✓" else "✗"} Default Phone App (${if (phoneOk) "Active" else "Tap to Set"})")
        actions.add {
            if (phoneOk && isXiaomi) openSystemDefaultApps(activity) else onRequestDialerRole()
        }

        labels.add("${if (smsOk) "✓" else "✗"} Default SMS App (${if (smsOk) "Active" else "Tap to Set"})")
        actions.add {
            if (smsOk && isXiaomi) openSystemDefaultApps(activity) else onRequestSmsRole()
        }

        labels.add("${if (batteryOk) "✓" else "✗"} Battery Saver: No Restrictions")
        actions.add { requestIgnoreBatteryOptimizations(activity) }

        if (isXiaomi) {
            labels.add("⚙ Xiaomi MIUI: Enable Autostart")
            actions.add { openXiaomiAutostart(activity) }

            labels.add("⚙ Xiaomi MIUI: Lock Screen & Background Pop-ups")
            actions.add { openXiaomiOtherPermissions(activity) }
        }

        labels.add("⚙ Open System Default Apps Settings (MIUI Fix)")
        actions.add { openSystemDefaultApps(activity) }

        if (hasGMsg) {
            labels.add("💬 Open Google Messages (Turn OFF RCS Chats)")
            actions.add { openGoogleMessagesToDisableRcs(activity) }

            labels.add("🔕 Silence Google Messages Duplicate Alerts")
            actions.add { openGoogleMessagesNotifications(activity) }
        }

        labels.add("🔒 Open SmartComm App Info (Android 15+ Restricted Settings)")
        actions.add { openAppDetails(activity) }

        val title = if (isXiaomi) {
            "Fix Parallel Mode (Xiaomi / MIUI Setup)"
        } else {
            "Fix Parallel Mode & Default App Setup"
        }

        AlertDialog.Builder(activity)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                actions[which].invoke()
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
