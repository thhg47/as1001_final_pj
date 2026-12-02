package com.example.parentalcontrol.usage

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/** Thời gian dùng của một app */
data class AppUsage(
    val packageName: String,
    val appName: String,
    val totalMs: Long
)

object UsageRepository {

    /** Các package không tính (launcher, SystemUI, chính app mình) */
    private fun getIgnoredPackages(context: Context): Set<String> {
        val ignored = mutableSetOf(
            context.packageName,
            "com.android.systemui"
        )
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val launcher = context.packageManager
            .resolveActivity(homeIntent, 0)?.activityInfo?.packageName
        if (launcher != null) ignored.add(launcher)
        return ignored
    }

    /** Thời gian dùng từng app từ 0h hôm nay đến bây giờ */
    fun getUsageToday(context: Context): List<AppUsage> {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val zone = ZoneId.systemDefault()
        val start = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = System.currentTimeMillis()

        val events = usm.queryEvents(start, end)
        val event = UsageEvents.Event()

        val resumedAt = mutableMapOf<String, Long>()
        val totals = mutableMapOf<String, Long>()

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    resumedAt[pkg] = event.timeStamp
                }
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    val from = resumedAt.remove(pkg)
                    if (from != null) {
                        totals[pkg] = (totals[pkg] ?: 0L) + (event.timeStamp - from)
                    }
                }
            }
        }
        // App đang mở ngay lúc này: cộng nốt đến hiện tại
        resumedAt.forEach { (pkg, from) ->
            totals[pkg] = (totals[pkg] ?: 0L) + (end - from)
        }

        val ignored = getIgnoredPackages(context)
        val pm = context.packageManager

        return totals
            .filter { (pkg, ms) -> pkg !in ignored && ms >= 1000 }
            .map { (pkg, ms) ->
                val name = try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (e: Exception) {
                    pkg
                }
                AppUsage(pkg, name, ms)
            }
            .sortedByDescending { it.totalMs }
    }

    /** 6300000 ms -> "1h 45m" (cùng kiểu chữ web đang hiển thị) */
    fun formatDuration(ms: Long): String {
        val totalMinutes = ms / 60_000
        val h = totalMinutes / 60
        val m = totalMinutes % 60
        return if (h > 0) "${h}h ${m}m" else "${m}m"
    }

    /**
     * JSON mô phỏng đúng dạng "device" mà web (app.js) đang dùng:
     * id, name, os, status, screenTimeToday.
     * Thêm totalMinutes và apps để sau này backend dùng.
     */
    fun buildPayload(context: Context, usage: List<AppUsage>): JSONObject {
        val totalMs = usage.sumOf { it.totalMs }
        val androidId = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ANDROID_ID
        ) ?: "unknown"

        val apps = JSONArray()
        usage.forEach {
            apps.put(JSONObject().apply {
                put("package", it.packageName)
                put("name", it.appName)
                put("minutes", it.totalMs / 60_000)
            })
        }

        return JSONObject().apply {
            put("id", androidId)
            put("name", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("os", "Android ${Build.VERSION.RELEASE}")
            put("status", "online")
            put("screenTimeToday", formatDuration(totalMs))
            put("totalMinutes", totalMs / 60_000)
            put("apps", apps)
        }
    }
}