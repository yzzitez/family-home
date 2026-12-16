package com.family.home.data

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 配置只用 SharedPreferences 存一份 JSON。
 * 好处：导入导出就是"复制这段字符串"，迁移手机时不会掉数据。
 */
class ConfigRepository private constructor(private val app: Context) {

    private val sp = app.getSharedPreferences("family_home", Context.MODE_PRIVATE)

    var tiles: List<Tile>
        get() = readTiles()
        set(value) {
            sp.edit { putString(KEY_TILES, toJson(value).toString()) }
        }

    var pinHash: String
        get() = sp.getString(KEY_PIN, "") ?: ""
        set(value) = sp.edit { putString(KEY_PIN, value) }

    var wechatEnabled: Boolean
        get() = sp.getBoolean(KEY_WX_ON, true)
        set(value) = sp.edit { putBoolean(KEY_WX_ON, value) }

    var hideStatusBar: Boolean
        get() = sp.getBoolean(KEY_HIDE_STATUS, true)
        set(value) = sp.edit { putBoolean(KEY_HIDE_STATUS, value) }

    /** 只替换首页显示，相册原始配置和照片不动，关掉后立即恢复。 */
    var showBatteryTile: Boolean
        get() = sp.getBoolean(KEY_BATTERY_TILE, true)
        set(value) = sp.edit { putBoolean(KEY_BATTERY_TILE, value) }

    var barHeightDp: Int
        get() = sp.getInt(KEY_BAR_H, 56)
        set(value) = sp.edit { putInt(KEY_BAR_H, value) }

    /** 空字符串表示首页使用默认背景；自定义图片保存在应用私有目录。 */
    var wallpaperPath: String
        get() = sp.getString(KEY_WALLPAPER, "") ?: ""
        set(value) = sp.edit { putString(KEY_WALLPAPER, value) }

    var maintainUntil: Long
        get() = sp.getLong(KEY_MAINTAIN, 0L)
        set(value) = sp.edit { putLong(KEY_MAINTAIN, value) }

    var barHiddenUntil: Long
        get() = sp.getLong(KEY_BAR_HIDE, 0L)
        set(value) = sp.edit { putLong(KEY_BAR_HIDE, value) }

    var lastCallResult: String
        get() = sp.getString(KEY_LAST_CALL, "无") ?: "无"
        set(value) = sp.edit { putString(KEY_LAST_CALL, value) }

    var lastNavigationAction: String
        get() = sp.getString(KEY_LAST_NAVIGATION, "") ?: ""
        set(value) = sp.edit { putString(KEY_LAST_NAVIGATION, value) }

    fun recordNavigationAction(message: String) {
        // 保留少量带时间的动作，排查后手动回家不会覆盖掉拨号时的关键动作。
        val entries = lastNavigationAction.lineSequence().filter { it.isNotBlank() }.toList()
        lastNavigationAction = (entries + message).takeLast(6).joinToString("\n")
    }

    fun isMaintainMode(): Boolean = System.currentTimeMillis() < maintainUntil

    fun photoDir(): File = File(app.filesDir, "photos").apply { mkdirs() }
    fun voiceDir(): File = File(app.filesDir, "voices").apply { mkdirs() }

    fun exportJson(): String = JSONObject().apply {
        put("tiles", toJson(tiles))
        put("wechatEnabled", wechatEnabled)
        put("barHeightDp", barHeightDp)
        put("hideStatusBar", hideStatusBar)
        put("showBatteryTile", showBatteryTile)
    }.toString(2)

    fun importJson(raw: String): Boolean = runCatching {
        val o = JSONObject(raw)
        val arr = o.optJSONArray("tiles") ?: return false
        val list = ArrayList<Tile>()
        for (i in 0 until arr.length()) list.add(Tile.fromJson(arr.getJSONObject(i)))
        tiles = list
        wechatEnabled = o.optBoolean("wechatEnabled", true)
        barHeightDp = o.optInt("barHeightDp", 56)
        hideStatusBar = o.optBoolean("hideStatusBar", true)
        showBatteryTile = o.optBoolean("showBatteryTile", true)
        true
    }.getOrDefault(false)

    private fun readTiles(): List<Tile> {
        val raw = sp.getString(KEY_TILES, null) ?: return defaultTiles()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<Tile>()
            for (i in 0 until arr.length()) list.add(Tile.fromJson(arr.getJSONObject(i)))
            if (list.isEmpty()) defaultTiles() else list
        }.getOrDefault(defaultTiles())
    }

    private fun toJson(list: List<Tile>): JSONArray = JSONArray().apply {
        list.forEach { put(it.toJson()) }
    }

    companion object {
        private const val KEY_TILES = "tiles"
        private const val KEY_PIN = "pin"
        private const val KEY_WX_ON = "wx_on"
        private const val KEY_BAR_H = "bar_h"
        private const val KEY_HIDE_STATUS = "hide_status"
        private const val KEY_BATTERY_TILE = "battery_tile"
        private const val KEY_WALLPAPER = "wallpaper_path"
        private const val KEY_MAINTAIN = "maintain"
        private const val KEY_BAR_HIDE = "bar_hide"
        private const val KEY_LAST_CALL = "last_call"
        private const val KEY_LAST_NAVIGATION = "last_navigation"

        @Volatile
        private var instance: ConfigRepository? = null

        fun get(context: Context): ConfigRepository =
            instance ?: synchronized(this) {
                instance ?: ConfigRepository(context.applicationContext).also { instance = it }
            }

        /** 3 行 × 2 列。顺序就是屏幕从左到右、从上到下。 */
        fun defaultTiles(): List<Tile> = listOf(
            Tile("p1", Tile.Kind.PERSON, "大儿子", 0xFFFF6D00.toInt()),
            Tile("p2", Tile.Kind.PERSON, "闺女", 0xFF1565C0.toInt()),
            Tile("p3", Tile.Kind.PERSON, "小孙子", 0xFF6A1B9A.toInt()),
            Tile("p4", Tile.Kind.PERSON, "老三", 0xFF2E7D32.toInt()),
            Tile("a1", Tile.Kind.APP, "抖音", 0xFFE91E63.toInt(), pkg = "com.ss.android.ugc.aweme"),
            Tile("g1", Tile.Kind.GALLERY, "相册", 0xFF00838F.toInt())
        )
    }
}
