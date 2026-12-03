package com.example.slimapp

import android.content.Context
import android.os.Build
import java.util.UUID

class IntercomPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("intercom_prefs", Context.MODE_PRIVATE)

    val selfDeviceId: String
        @Synchronized get() {
            prefs.getString("self_id", null)?.let { return it }
            val generated = "app_" + UUID.randomUUID().toString().take(12)
            prefs.edit().putString("self_id", generated).apply()
            return generated
        }

    var deviceLabel: String
        get() = prefs.getString("label", null) ?: Build.MODEL.orEmpty().ifBlank { "手机/平板" }
        set(value) {
            val cleaned = value.trim().take(24)
            if (cleaned.isNotEmpty()) prefs.edit().putString("label", cleaned).apply()
        }

    var intercomOn: Boolean
        get() = prefs.getBoolean("intercom_on", true)
        set(value) = prefs.edit().putBoolean("intercom_on", value).apply()

    /** 自动播放时的最低媒体音量百分比 */
    var minVolumePercent: Int
        get() = prefs.getInt("min_volume", 65).coerceIn(10, 100)
        set(value) = prefs.edit().putInt("min_volume", value.coerceIn(10, 100)).apply()

    var quietEnabled: Boolean
        get() = prefs.getBoolean("quiet_on", false)
        set(value) = prefs.edit().putBoolean("quiet_on", value).apply()

    var quietStartMinutes: Int
        get() = prefs.getInt("quiet_start", 22 * 60 + 30)
        set(value) = prefs.edit().putInt("quiet_start", value).apply()

    var quietEndMinutes: Int
        get() = prefs.getInt("quiet_end", 7 * 60)
        set(value) = prefs.edit().putInt("quiet_end", value).apply()

    /** 语音目标；空字符串表示全部设备 */
    var targetId: String
        get() = prefs.getString("target_id", "").orEmpty()
        set(value) = prefs.edit().putString("target_id", value).apply()

    /** 已删除（屏蔽）的 App 设备：id -> 名称 */
    fun blockedPeers(): Map<String, String> =
        prefs.getStringSet("blocked", emptySet()).orEmpty().associate {
            it.substringBefore('\n') to it.substringAfter('\n')
        }

    @Synchronized
    fun blockPeer(id: String, label: String) {
        val set = prefs.getStringSet("blocked", emptySet()).orEmpty().toMutableSet()
        set.add(id + "\n" + label)
        prefs.edit().putStringSet("blocked", set).apply()
        if (targetId == id) targetId = ""
    }

    fun clearBlocked() = prefs.edit().remove("blocked").apply()

    fun isInQuietHours(nowMinutes: Int): Boolean {
        if (!quietEnabled) return false
        val start = quietStartMinutes
        val end = quietEndMinutes
        if (start == end) return false
        return if (start < end) nowMinutes in start until end else nowMinutes >= start || nowMinutes < end
    }
}
