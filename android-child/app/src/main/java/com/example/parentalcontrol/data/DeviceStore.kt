package com.example.parentalcontrol.data

import android.content.Context

/** Lưu địa chỉ server và token thiết bị để lần sau khỏi nhập lại PIN */
class DeviceStore(context: Context) {

    private val prefs =
        context.applicationContext.getSharedPreferences("device_prefs", Context.MODE_PRIVATE)

    val serverUrl: String
        get() = prefs.getString("server_url", DEFAULT_URL) ?: DEFAULT_URL

    val deviceToken: String?
        get() = prefs.getString("device_token", null)

    val deviceId: String?
        get() = prefs.getString("device_id", null)

    var limitHours: Int
        get() = prefs.getInt("limit_hours", 3)
        set(value) {
            prefs.edit().putInt("limit_hours", value).apply()
        }

    val isPaired: Boolean
        get() = deviceToken != null

    fun saveServerUrl(url: String) {
        prefs.edit().putString("server_url", url).apply()
    }

    fun savePairing(deviceId: String, token: String, limitHours: Int) {
        prefs.edit()
            .putString("device_id", deviceId)
            .putString("device_token", token)
            .putInt("limit_hours", limitHours)
            .apply()
    }

    fun clearPairing() {
        prefs.edit().remove("device_id").remove("device_token").apply()
    }

    companion object {
        const val DEFAULT_URL = "http://10.0.2.2:8080"
    }
}