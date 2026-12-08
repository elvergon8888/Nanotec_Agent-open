package com.nanotec.core.tools

import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.LocationManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.app.NotificationManagerCompat
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class AndroidDeviceBridge(private val context: Context) : DeviceBridge {
    override suspend fun info(): JsonObject = buildJsonObject {
        put("manufacturer", Build.MANUFACTURER)
        put("model", Build.MODEL)
        put("sdk", Build.VERSION.SDK_INT)
        put("abi", Build.SUPPORTED_ABIS.joinToString(","))
        put("termux", runCatching { context.packageManager.getPackageInfo("com.termux", 0) }.isSuccess)
    }

    override suspend fun battery(): JsonObject = buildJsonObject {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        put("level", if (scale > 0) level * 100 / scale else -1)
        put("status", intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1)
    }

    override suspend fun wifi(): JsonObject = buildJsonObject {
        val manager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        put("enabled", manager.isWifiEnabled)
    }

    override suspend fun bluetooth(): JsonObject = buildJsonObject {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        put("supported", adapter != null)
        put("enabled", adapter?.isEnabled == true)
    }

    override suspend fun location(): JsonObject = buildJsonObject {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val location = manager.getProviders(true).asSequence()
            .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
            .firstOrNull()
        if (location == null) {
            put("available", false)
        } else {
            put("available", true)
            put("latitude", location.latitude)
            put("longitude", location.longitude)
            put("accuracy", location.accuracy)
            put("provider", location.provider)
        }
    }

    override suspend fun camera(): JsonObject = buildJsonObject {
        put("available", context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA))
    }

    override suspend fun microphone(): JsonObject = buildJsonObject {
        put("available", context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE))
    }

    override suspend fun storage(): JsonObject = buildJsonObject {
        val stat = StatFs(Environment.getDataDirectory().absolutePath)
        put("totalBytes", stat.totalBytes)
        put("freeBytes", stat.freeBytes)
        put("availableBytes", stat.availableBytes)
    }

    override suspend fun sensors(): JsonObject = buildJsonObject {
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        put("count", manager.getSensorList(Sensor.TYPE_ALL).size)
        put("names", manager.getSensorList(Sensor.TYPE_ALL).joinToString(",") { it.name })
    }

    override suspend fun notifications(): JsonObject = buildJsonObject {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        put("enabled", NotificationManagerCompat.from(context).areNotificationsEnabled())
        put("importance", manager.importance)
    }

    override suspend fun apps(): JsonObject = buildJsonObject {
        val apps = context.packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        put("count", apps.size)
        put("packages", apps.joinToString(",") { it.packageName })
    }

    override suspend fun contacts(): JsonObject = countQuery(ContactsContract.CommonDataKinds.Phone.CONTENT_URI)
    override suspend fun calendar(): JsonObject = countQuery(CalendarContract.Events.CONTENT_URI)
    override suspend fun sms(): JsonObject = countQuery(Telephony.Sms.CONTENT_URI)
    override suspend fun callLog(): JsonObject = countQuery(CallLog.Calls.CONTENT_URI)

    private fun countQuery(uri: Uri): JsonObject = buildJsonObject {
        context.contentResolver.query(uri, arrayOf("_id"), null, null, null)?.use { cursor ->
            put("count", cursor.count)
        } ?: put("count", 0)
    }
}
