package com.swonal.wear.health

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Resolves the required runtime permissions for Wear OS Heart Rate & Workout tracking.
 *
 * Pixel Watch 5 (Wear OS 5 / 6, API 34–36):
 * - API 36+ with targetSdk >= 36 (Android 16 / Wear OS 6): uses `android.permission.health.READ_HEART_RATE`
 * - API 30–35 (or API 36+ while targetSdk <= 35 compatibility mode): uses `android.permission.BODY_SENSORS`
 * - API 33+: adds `POST_NOTIFICATIONS` for the Foreground Service / Ongoing Activity indicator
 */
object WearPermissions {
    const val READ_HEART_RATE = "android.permission.health.READ_HEART_RATE"

    fun requiredPermissions(
        sdkInt: Int = Build.VERSION.SDK_INT,
        targetSdk: Int = 35
    ): List<String> = buildList {
        if (sdkInt >= 36 && targetSdk >= 36) {
            add(READ_HEART_RATE)
        } else {
            add(Manifest.permission.BODY_SENSORS)
        }
        add(Manifest.permission.ACTIVITY_RECOGNITION)
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Returns permissions required to legally start `FOREGROUND_SERVICE_TYPE_HEALTH`. */
    fun requiredHealthFgsPermissions(
        sdkInt: Int = Build.VERSION.SDK_INT,
        targetSdk: Int = 35
    ): List<String> = buildList {
        if (sdkInt >= 36 && targetSdk >= 36) {
            add(READ_HEART_RATE)
        } else {
            add(Manifest.permission.BODY_SENSORS)
        }
        add(Manifest.permission.ACTIVITY_RECOGNITION)
    }

    fun missingPermissions(context: Context): List<String> {
        val targetSdk = context.applicationInfo?.targetSdkVersion ?: 35
        return requiredPermissions(Build.VERSION.SDK_INT, targetSdk).filter { perm ->
            context.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasHealthFgsPermissions(context: Context): Boolean {
        val targetSdk = context.applicationInfo?.targetSdkVersion ?: 35
        return requiredHealthFgsPermissions(Build.VERSION.SDK_INT, targetSdk).all { perm ->
            context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        }
    }
}
