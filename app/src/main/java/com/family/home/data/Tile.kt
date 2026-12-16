package com.family.home.data

import org.json.JSONObject

/**
 * 首页上的一个格子。
 * PERSON  = 家人，点两次发起微信视频
 * APP     = 普通应用（抖音）
 * GALLERY = 相册
 * BATTERY = 电量（可由首页相册格临时替换显示，不删除原配置）
 */
data class Tile(
    val id: String,
    val kind: Kind,
    val label: String,
    val color: Int,
    val photoPath: String? = null,
    val wechatRemark: String? = null,
    val pkg: String? = null,
    val voicePath: String? = null
) {
    enum class Kind { PERSON, APP, GALLERY, BATTERY }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("kind", kind.name)
        put("label", label)
        put("color", color)
        putOpt("photoPath", photoPath)
        putOpt("wechatRemark", wechatRemark)
        putOpt("pkg", pkg)
        putOpt("voicePath", voicePath)
    }

    companion object {
        fun fromJson(o: JSONObject) = Tile(
            id = o.optString("id", System.currentTimeMillis().toString()),
            kind = runCatching { Kind.valueOf(o.optString("kind")) }.getOrDefault(Kind.APP),
            label = o.optString("label"),
            color = o.optInt("color", 0xFF2E7D32.toInt()),
            photoPath = o.optString("photoPath").ifEmpty { null },
            wechatRemark = o.optString("wechatRemark").ifEmpty { null },
            pkg = o.optString("pkg").ifEmpty { null },
            voicePath = o.optString("voicePath").ifEmpty { null }
        )
    }
}
