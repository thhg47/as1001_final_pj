package com.example.parentalcontrol.network

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class ApiException(message: String, val code: Int = 0) : Exception(message)

data class PairResult(
    val deviceId: String,
    val deviceToken: String,
    val dailyLimitHours: Int
)

object ApiClient {

    /** "192.168.1.5:8080/" -> "http://192.168.1.5:8080" */
    fun normalizeUrl(raw: String): String {
        var u = raw.trim().trimEnd('/')
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        return u
    }

    /** POST /api/v1/devices/pair */
    fun pair(baseUrl: String, pin: String, deviceName: String, os: String): PairResult {
        val body = JSONObject()
            .put("pin", pin)
            .put("device_name", deviceName)
            .put("os", os)
        val res = request("POST", baseUrl, "/api/v1/devices/pair", body, null)
        return PairResult(
            deviceId = res.getString("device_id"),
            deviceToken = res.getString("device_token"),
            dailyLimitHours = res.getJSONObject("config").getInt("daily_limit_hours")
        )
    }

    /** POST /api/v1/device/heartbeat, trả về giới hạn giờ mới nhất */
    fun heartbeat(baseUrl: String, deviceToken: String, minutes: Int): Int {
        val body = JSONObject().put("screen_time_minutes", minutes)
        val res = request("POST", baseUrl, "/api/v1/device/heartbeat", body, deviceToken)
        return res.getInt("daily_limit_hours")
    }

    private fun request(
        method: String,
        baseUrl: String,
        path: String,
        body: JSONObject?,
        deviceToken: String?
    ): JSONObject {
        val conn = URL(normalizeUrl(baseUrl) + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "application/json")
            if (deviceToken != null) conn.setRequestProperty("X-Device-Token", deviceToken)
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw ApiException(parseError(text, code), code)
            return JSONObject(text)
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ApiException(
                "Không kết nối được server. Kiểm tra backend đang chạy, địa chỉ, và lệnh adb reverse."
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun parseError(text: String, code: Int): String {
        return try {
            val detail = JSONObject(text).opt("detail")
            when (detail) {
                is String -> detail
                is JSONArray -> "Dữ liệu gửi lên không hợp lệ"
                else -> "Lỗi $code"
            }
        } catch (e: Exception) {
            "Lỗi $code"
        }
    }
}