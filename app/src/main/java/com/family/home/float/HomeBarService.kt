package com.family.home.float

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.family.home.HomeActivity
import com.family.home.PinActivity
import com.family.home.R
import com.family.home.access.GuardService
import com.family.home.data.ConfigRepository
import com.family.home.ui.SettingsHoldGesture
import kotlin.math.roundToInt

/**
 * 底部常驻「回首页」条：老人在任何 App 里都能一键回桌面。
 *
 * 为什么必须是前台 Service：这条栏要在别的 App 上层一直活着，后台进程随时会被系统冻结/杀掉；
 * Android 14 起用 startForegroundService 拉起后必须在 5 秒内 startForeground，否则系统直接崩应用，
 * 所以常驻低优先级通知是硬要求，不是可选项。
 *
 * 为什么全程 runCatching：悬浮窗权限可能在运行中被家长撤掉，addView / updateViewLayout 会抛
 * SecurityException 或 BadTokenException。这里任何一处崩掉，老人屏幕上就少一条能回家的路，
 * 因此全部降级为"静默退出"，绝不冒泡。全文件不用 !!，遵循工程约定。
 */
class HomeBarService : Service() {

    private lateinit var config: ConfigRepository
    private val handler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var barView: View? = null
    private var barParams: WindowManager.LayoutParams? = null

    /** 条上两块（左「返回」右「回首页」）各挂一个手势监听，统一在这里回收。 */
    private val gestures = ArrayList<SettingsHoldGesture>()

    /**
     * 低频巡检：家长可能在设置页改了条高、进了维护模式、或者临时隐藏了回家条，
     * 这里每 2 秒对齐一次，比在设置页发广播简单，也不会漏掉。
     */
    private val tick = object : Runnable {
        override fun run() {
            applyState()
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        config = ConfigRepository.get(this)
        windowManager = getSystemService(WindowManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14：ContextCompat.startForegroundService 拉起后必须尽快 startForeground，
        // 否则系统按"该服务没进前台"直接崩应用。所以先无条件满足这个契约（低优先级通知），
        // 再做别的判断；后面的失败分支会顺手把通知一起撤掉。
        if (!startForegroundSafely()) {
            stopSelf()
            return START_NOT_STICKY
        }

        // 悬浮窗权限被撤掉（家长在设置里关了，或者从没给过）：不留窗口、不留通知，静默退出，
        // 绝不弹提示、绝不崩。HomeActivity 每次回桌面都会再拉一次，权限补上后自动回来。
        if (!Settings.canDrawOverlays(this)) {
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }

        applyState()
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, TICK_MS)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        cancelGestures()
        removeBar()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { NotificationManagerCompat.from(this).cancel(NOTIF_ID) }
        super.onDestroy()
    }

    // ---------------- 前台通知 ----------------

    private fun startForegroundSafely(): Boolean {
        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            // Android 13 及以下不认识 specialUse，传 0 让系统按 manifest 里的声明处理。
            0
        }
        return runCatching {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
        }.isSuccess
    }

    private fun buildNotification(): Notification {
        ensureChannel()

        // 点通知也回首页：家长在通知栏里看到这条，知道 App 还活着。
        val tap = PendingIntent.getActivity(
            this,
            0,
            Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_home)
            .setContentTitle(getString(R.string.bar_notif_title))
            .setContentText(getString(R.string.bar_notif_text))
            .setContentIntent(tap)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        // IMPORTANCE_LOW：常驻但不响不震，不打扰老人。
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.bar_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.setShowBadge(false)
        channel.description = getString(R.string.bar_channel_desc)
        channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        runCatching { nm.createNotificationChannel(channel) }
    }

    // ---------------- 悬浮条 ----------------

    private fun applyState() {
        // 临时隐藏（设置页可写 barHiddenUntil）：整窗移除，避免留一条吃触摸的透明带。
        if (System.currentTimeMillis() < config.barHiddenUntil) {
            removeBar()
            return
        }
        // 系统在权限被撤、或清理悬浮窗时会直接把窗口收走，此时引用还在但已经没挂在窗口上，
        // 这里先作废旧引用，下次循环才能重新挂上去。
        val existing = barView
        if (existing != null && !existing.isAttachedToWindow) {
            barView = null
            barParams = null
        }

        if (barView == null && !addBar()) {
            // 权限刚被撤销或系统拒绝加窗：静默退出，不要弹任何东西。
            stopSelf()
            return
        }
        val view = barView ?: return
        val params = barParams ?: return
        val manager = windowManager ?: return

        // 页面里可调 40/56/72dp，改了高度立刻生效。
        val wantHeight = dpToPx(config.barHeightDp)
        if (params.height != wantHeight) {
            params.height = wantHeight
            runCatching { manager.updateViewLayout(view, params) }
        }

        // 维护模式下淡一点，家属能认出"现在是维护状态"。
        val wantAlpha = if (config.isMaintainMode()) 0.4f else 1f
        if (view.alpha != wantAlpha) view.alpha = wantAlpha
    }

    private fun addBar(): Boolean {
        val manager = windowManager ?: return false
        val view = runCatching { LayoutInflater.from(this).inflate(R.layout.bar_home, null) }
            .getOrNull() ?: return false

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            dpToPx(config.barHeightDp),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
        }

        val ok = runCatching {
            manager.addView(view, params)
            true
        }.getOrElse { false }

        if (!ok) {
            runCatching { manager.removeViewImmediate(view) }
            return false
        }

        barView = view
        barParams = params

        // 文案统一在 res/values/strings.xml，layout 里不写死，避免两份中文各改各的。
        view.findViewById<TextView>(R.id.barLabel)?.text = getString(R.string.home_bar)
        view.findViewById<TextView>(R.id.barBackLabel)?.text = getString(R.string.bar_back)

        bindGesture(view)
        return true
    }

    private fun removeBar() {
        val view = barView ?: return
        barView = null
        barParams = null
        cancelGestures()
        runCatching { windowManager?.removeViewImmediate(view) }
    }

    private fun cancelGestures() {
        gestures.forEach { it.cancel() }
        gestures.clear()
    }

    // 左块短按返回、右块短按回首页；两块按住 2.5 秒提示，5 秒进密码页。
    private fun bindGesture(view: View) {
        cancelGestures()
        view.findViewById<View>(R.id.barBack)?.let { back ->
            gestures.add(SettingsHoldGesture(back, { globalBack() }, { openPin() }))
        }
        view.findViewById<View>(R.id.barHome)?.let { home ->
            gestures.add(SettingsHoldGesture(home, { openHome() }, { openPin() }))
        }
    }

    /**
     * 执行一次系统返回。
     * 正常路径走无障碍的全局返回；无障碍被关掉时退到 root 的 input 按键，
     * 因为导航键已经隐藏，这个按钮是老人唯一的退出口，不能静默失败。
     */
    private fun globalBack() {
        if (GuardService.globalBack()) return
        val ok = runCatching {
            Runtime.getRuntime().exec(arrayOf("sh", "-c", "su -c 'input keyevent 4'")).waitFor() == 0
        }.getOrDefault(false)
        if (!ok) {
            Toast.makeText(
                this,
                getString(R.string.bar_back_failed),
                Toast.LENGTH_SHORT
            ).show()
        }
    }
    // ---------------- 跳转 ----------------

    private fun openHome() {
        // singleTask 的 HomeActivity + REORDER_TO_FRONT：已经在栈里就拎到最前面并走 onNewIntent，
        // 不会给老人堆出一叠首页。
        val i = Intent(this, HomeActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        runCatching { startActivity(i) }
    }

    private fun openPin() {
        val i = Intent(this, PinActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // 静默吞异常等于"按了没反应"，宁可弹一句错，也别让家属猜。
        runCatching { startActivity(i) }.onFailure { e ->
            android.widget.Toast.makeText(
                this,
                getString(R.string.open_settings_failed, e.javaClass.simpleName + ": " + e.message),
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val CHANNEL_ID = "home_bar_channel"
        private const val NOTIF_ID = 2001
        private const val TICK_MS = 2_000L

        // 文案统一在 res/values/strings.xml（bar_channel_* / bar_notif_* / home_bar），
        // 这里不再保留 Kotlin 常量：integrator 已合并，避免两份中文各改各的。
    }
}
