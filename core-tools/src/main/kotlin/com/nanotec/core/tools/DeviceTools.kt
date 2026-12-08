package com.nanotec.core.tools

import com.nanotec.core.security.AuthorizationToken
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class DeviceCapabilityTool(
    override val name: String,
    override val description: String,
    override val actionName: String,
    private val requiredAndroidPermission: String?,
    private val fetcher: suspend (DeviceBridge) -> JsonObject
) : NanotecTool {
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources =
        CanonicalToolResources(
            targets = listOf("device:$name"),
            hashSha256 = CorePathGuard.hashTargets(listOf("device:$name")),
            previewSummary = "Dispositivo: $name"
        )

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String {
        ctx.gate.verifyAndConsume(token, actionName, listOf("device:$name")).getOrThrow()
        if (requiredAndroidPermission != null) {
            val granted = ctx.runtimePermissions.ensurePermission(requiredAndroidPermission)
            if (!granted) throw SecurityException("Permiso Android denegado")
        }
        return fetcher(ctx.deviceBridge).toString()
    }
}

object DeviceToolsFactory {
    fun createAll(): List<NanotecTool> = listOf(
        DeviceCapabilityTool("device_info", "Información del dispositivo", "device:info", null) { it.info() },
        DeviceCapabilityTool("device_battery", "Estado de batería", "device:battery", null) { it.battery() },
        DeviceCapabilityTool("device_wifi", "Estado Wi-Fi", "device:wifi", "android.permission.ACCESS_WIFI_STATE") { it.wifi() },
        DeviceCapabilityTool("device_bluetooth", "Estado Bluetooth", "device:bluetooth", "android.permission.BLUETOOTH") { it.bluetooth() },
        DeviceCapabilityTool("device_location", "Ubicación GPS", "device:location", "android.permission.ACCESS_FINE_LOCATION") { it.location() },
        DeviceCapabilityTool("device_camera", "Acceso a cámara", "device:camera", "android.permission.CAMERA") { it.camera() },
        DeviceCapabilityTool("device_microphone", "Acceso a micrófono", "device:microphone", "android.permission.RECORD_AUDIO") { it.microphone() },
        DeviceCapabilityTool("device_storage", "Uso de almacenamiento", "device:storage", "android.permission.READ_EXTERNAL_STORAGE") { it.storage() },
        DeviceCapabilityTool("device_sensors", "Lectura de sensores", "device:sensors", null) { it.sensors() },
        DeviceCapabilityTool("device_notifications", "Notificaciones activas", "device:notifications", null) { it.notifications() },
        DeviceCapabilityTool("device_apps", "Aplicaciones instaladas", "device:apps", null) { it.apps() },
        DeviceCapabilityTool("device_contacts", "Contactos del usuario", "device:contacts", "android.permission.READ_CONTACTS") { it.contacts() },
        DeviceCapabilityTool("device_calendar", "Eventos de calendario", "device:calendar", "android.permission.READ_CALENDAR") { it.calendar() },
        DeviceCapabilityTool("device_sms", "Mensajes SMS", "device:sms", "android.permission.READ_SMS") { it.sms() },
        DeviceCapabilityTool("device_call_log", "Registro de llamadas", "device:call_log", "android.permission.READ_CALL_LOG") { it.callLog() }
    )
}
