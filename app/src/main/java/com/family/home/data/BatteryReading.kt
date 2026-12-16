package com.family.home.data

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.family.home.R
import kotlin.math.roundToInt

/** 用系统电池广播读真实百分比；没有数据时明确未知，不把它显示成零电。 */
data class BatteryReading(val percent: Int?, val plugged: Boolean, val charging: Boolean, val full: Boolean) {
    fun adviceResource(): Int = when {
        percent == null -> R.string.battery_unknown
        full -> R.string.battery_full
        charging -> R.string.battery_charging
        plugged -> R.string.battery_plugged_not_charging
        percent <= 20 -> R.string.battery_charge_now
        percent <= 40 -> R.string.battery_charge_soon
        else -> R.string.battery_enough
    }

    fun speech(context: Context): String {
        val level = percent ?: return context.getString(R.string.battery_unknown)
        val advice = context.getString(adviceResource())
        return context.getString(R.string.battery_speech, level, advice)
    }

    companion object {
        fun read(context: Context): BatteryReading = fromIntent(
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        )

        fun fromIntent(intent: Intent?): BatteryReading {
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val percent = if (scale > 0 && level in 0..scale) {
                (level * 100.0 / scale).roundToInt().coerceIn(0, 100)
            } else null
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            return BatteryReading(
                percent,
                (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
                status == BatteryManager.BATTERY_STATUS_CHARGING,
                status == BatteryManager.BATTERY_STATUS_FULL
            )
        }
    }
}
