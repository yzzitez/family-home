package com.family.home.access

import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.provider.Settings
import android.widget.Toast
import android.os.SystemClock
import com.family.home.R
import com.family.home.data.ConfigRepository
import com.family.home.voice.Speaker

/**
 * 首页格子 → 微信自动拨号的唯一入口。
 *
 * 为什么"待拨任务"要落盘（SharedPreferences）而不是只放内存：
 * 无障碍服务被系统回收后是会重启的，任务只放内存的话重启即丢；
 * 但任务必须带过期时间，否则老人一小时后自己点开微信，会被拨给上一次的联系人。
 *
 * 为什么不在这里直接跑点击流程：点击需要 AccessibilityService 的窗口访问权，
 * 普通 Activity 拿不到，所以这里只"下单 + 拉起微信 + 叫醒服务"。
 */
object CallBridge {

    /** 微信包名。WeChatCallService / GuardService 都引用这个常量，避免三处各写一遍。 */
    const val WECHAT_PKG = "com.tencent.mm"

    /**
     * 进程内广播：无障碍服务没有 onStartCommand 可以调用（它是被系统 bind 的），
     * 所以"叫醒它"只能用广播；服务端在 onServiceConnected 里注册动态接收器。
     */
    const val ACTION_START_PENDING = "com.family.home.access.START_PENDING"

    private const val SP_NAME = "family_home_access"
    private const val KEY_REMARK = "pending_remark"
    private const val KEY_AT = "pending_at"

    /** 90 秒还没被服务取走就作废。老人从点格子到微信真的起来，实测 2~5 秒，90 秒足够宽。 */
    private const val PENDING_TTL_MS = 90_000L

    /**
     * 置任务、拉起微信，然后叫醒 WeChatCallService。
     *
     * 失败时同时写诊断、显示文字并播报，语音未配置也能看出问题。
     */
    fun request(context: Context, remark: String): Boolean {
        val app = context.applicationContext
        val name = remark.trim()
        val config = ConfigRepository.get(app)
        if (WeChatCallService.busy) {
            Toast.makeText(app, R.string.call_state_busy, Toast.LENGTH_LONG).show()
            return false
        }

        if (name.isEmpty()) {
            return reject(app, R.string.call_state_fail_no_remark)
        }

        // 总开关是最后一道闸：设置页关掉之后，即使调用方漏判也不能真拨出去
        if (!config.wechatEnabled) {
            return reject(app, R.string.call_state_skip_disabled)
        }

        if (!isServiceEnabled(app)) return reject(app, R.string.call_state_fail_accessibility)
        if (!WeChatCallService.connected) return reject(app, R.string.call_state_fail_service_disconnected)

        val launch = app.packageManager.getLaunchIntentForPackage(WECHAT_PKG)
        if (launch == null) {
            // 微信没装（或装成了别的应用分身）：不静默失败，直接喊人
            return reject(app, R.string.call_state_fail_no_wechat)
        }

        // 先建立可取消的触摸遮罩，再启动微信；失败时不隐藏回家条或继续自动点击。
        if (!WeChatCallService.prepareDialing()) return reject(app, R.string.call_fail_shield)
        // 先写任务再启动微信：服务是被窗口事件唤醒的，顺序反过来会读到空任务
        putPending(app, name)
        config.lastNavigationAction = ""
        config.lastCallResult = app.getString(R.string.call_state_pending, name)

        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val started = runCatching { app.startActivity(launch) }.isSuccess
        if (!started) {
            clearPending(app)
            return reject(app, R.string.call_state_fail_blocked)
        }

        kickService(app)
        val message = app.getString(R.string.call_state_pending, name)
        Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        return true
    }

    fun isServiceEnabled(context: Context): Boolean {
        val expected = ComponentName(context, WeChatCallService::class.java)
        val raw = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: return false
        return raw.split(':').any { ComponentName.unflattenFromString(it) == expected }
    }

    private fun reject(context: Context, message: Int): Boolean {
        WeChatCallService.releasePreparedDialing()
        clearPending(context)
        val text = context.getString(message)
        ConfigRepository.get(context).lastCallResult = text
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        Speaker.init(context)
        Speaker.say(text)
        return false
    }

    /**
     * 读一下待拨任务但不消费。服务用它在"要不要开始"这一步做判断，
     * 真正开始跑状态机时才 [consume]，避免重复启动两条流程。
     */
    fun peek(context: Context): String? {
        val sp = sp(context)
        val name = sp.getString(KEY_REMARK, null) ?: return null
        val at = sp.getLong(KEY_AT, 0L)
        val now = SystemClock.elapsedRealtime()
        // at<=0 或 now<at 说明是重启前的旧记录（elapsedRealtime 归零过），一律作废
        if (at <= 0L || now < at || now - at > PENDING_TTL_MS) {
            clearPending(context)
            return null
        }
        val trimmed = name.trim()
        return if (trimmed.isEmpty()) null else trimmed
    }

    /** 取走任务并清掉，保证同一通电话只被一个流程领走。 */
    fun consume(context: Context): String? {
        val name = peek(context) ?: return null
        clearPending(context)
        return name
    }

    fun clearPending(context: Context) {
        runCatching {
            sp(context).edit().remove(KEY_REMARK).remove(KEY_AT).apply()
        }
    }

    private fun kickService(app: Context) {
        // 已确认拨号服务连接后，用包内广播通知它领取任务。
        runCatching {
            val i = Intent(ACTION_START_PENDING)
                .setPackage(app.packageName)
                .putExtra(KEY_REMARK, "kick")
            app.sendBroadcast(i)
        }
    }

    private fun sp(context: Context) =
        context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)

    private fun putPending(context: Context, name: String) {
        sp(context).edit()
            .putString(KEY_REMARK, name)
            .putLong(KEY_AT, SystemClock.elapsedRealtime())
            .apply()
    }
}
