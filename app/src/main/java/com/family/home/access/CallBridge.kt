package com.family.home.access

import android.content.Context
import android.content.Intent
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
     * 返回 false 表示"这通电话没指望了"。当前 HomeActivity 忽略返回值（契约写死），
     * 所以失败提示由本方法自己播报，保证老人一定能听到，而不是沉默。
     */
    fun request(context: Context, remark: String): Boolean {
        val app = context.applicationContext
        val name = remark.trim()
        val config = ConfigRepository.get(app)

        if (name.isEmpty()) {
            config.lastCallResult = app.getString(R.string.call_state_fail_no_remark)
            return false
        }

        // 总开关是最后一道闸：设置页关掉之后，即使调用方漏判也不能真拨出去
        if (!config.wechatEnabled) {
            config.lastCallResult = app.getString(R.string.call_state_skip_disabled)
            return false
        }

        val launch = app.packageManager.getLaunchIntentForPackage(WECHAT_PKG)
        if (launch == null) {
            // 微信没装（或装成了别的应用分身）：不静默失败，直接喊人
            config.lastCallResult = app.getString(R.string.call_state_fail_no_wechat)
            speakNeedHelp(app)
            return false
        }

        // 先写任务再启动微信：服务是被窗口事件唤醒的，顺序反过来会读到空任务
        putPending(app, name)
        config.lastCallResult = app.getString(R.string.call_state_pending, name)

        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val started = runCatching { app.startActivity(launch) }.isSuccess
        if (!started) {
            clearPending(app)
            config.lastCallResult = app.getString(R.string.call_state_fail_blocked)
            return false
        }

        kickService(app)
        return true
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
        // 无障碍没开时这条广播没人收：静默失败即可，lastCallResult 已经写了"进行中"，
        // 设置页诊断区能看出来是"服务没开"，不需要崩给老人看
        runCatching {
            val i = Intent(ACTION_START_PENDING)
                .setPackage(app.packageName)
                .putExtra(KEY_REMARK, "kick")
            app.sendBroadcast(i)
        }
    }

    private fun speakNeedHelp(app: Context) {
        runCatching {
            Speaker.init(app)
            Speaker.say(app.getString(R.string.speak_wechat_missing))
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
