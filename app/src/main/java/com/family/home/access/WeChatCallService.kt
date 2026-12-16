package com.family.home.access

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateFormat
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import android.view.View
import android.view.LayoutInflater
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import com.family.home.HomeActivity
import androidx.core.content.ContextCompat
import com.family.home.R
import com.family.home.data.ConfigRepository
import com.family.home.voice.Speaker
import com.family.home.float.HomeBarService

/**
 * 微信自动拨视频的状态机。
 *
 * 为什么用"定时重试"而不是"事件里直接往下点"：
 * 微信每渲染一下都会甩出好几条 TYPE_WINDOW_CONTENT_CHANGED，事件里直接点会点在半成品页面上，
 * 出现"点了通讯录又跳回来"的鬼畜行为。这里改成事件只负责"开始"，
 * 之后每一步都由 tick 隔 300~600ms 去读当前界面、确认识别到了才点。
 *
 * 全程不 sleep、不占用主线程：所有等待都是 handler.postDelayed。
 */
class WeChatCallService : AccessibilityService() {

    companion object {
        private var activeService: WeChatCallService? = null
        private const val SHIELD_TITLE = "FamilyHomeDialingShield"

        fun prepareDialing(): Boolean = runCatching { activeService?.prepareShield() == true }.getOrDefault(false)

        fun isDialingShieldVisible(): Boolean = activeService?.shield?.isAttachedToWindow == true

        fun releasePreparedDialing() {
            activeService?.let { if (!it.running) it.removeShield() }
        }
        var connected = false
            private set
        var busy = false
            private set
        const val STEP_WAIT_HOME = 0
        const val STEP_CONTACTS = 1
        const val STEP_CONTACT = 2
        const val STEP_CALL_MENU = 3
        const val STEP_VIDEO = 4
        const val STEP_DONE = 5
        const val STEP_VERIFY = 6

        /** 含返回首页和翻找联系人，40 秒是硬上限；各步骤仍有更短的超时。 */
        private const val TOTAL_MS = 40_000L
        /** 每步动作之后的留白，页面没渲染完就点是最常见的失败原因，取 300~600 的中值。 */
        const val STEP_GAP_MS = 450L
        /** 同一步没成功时的重试间隔。 */
        const val RETRY_GAP_MS = 300L
        /** 同一 step 的动作最小间隔，防事件风暴。 */
        const val DEBOUNCE_MS = 300L
        private const val MAX_SCROLL = 40
        const val MAX_UP_LEVELS = 12

        // 微信自己的界面文案，不能进 strings.xml：这些是要"原样匹配微信 UI"的，
        // 一旦被翻译就点不到控件了。DESIGN 8 允许 wechat-access 用 Kotlin 常量。
        const val T_CONTACTS = "通讯录"
        const val T_CALL_MENU = "音视频通话"
        const val T_VIDEO = "视频通话"
    }

    private val handler = Handler(Looper.getMainLooper())

    private var running = false
    private var step = STEP_WAIT_HOME
    private var remark = ""
    private var startedAt = 0L
    private var stepDeadline = 0L
    private var lastActStep = -1
    private var lastActAt = 0L
    private var scrollTries = 0
    private var resettingContacts = true
    private var backTries = 0
    private var lastBackAt = 0L
    private var sawWeChat = false
    private var weChatActivity = ""

    /** 是否真的收到过微信的窗口状态变化，用来判断"微信起来了"而不是"残留的旧窗口"。 */
    private var weChatEventSeen = false
    private var lastForegroundPkg: String? = null
    private var stableTicks = 0
    private var awayTicks = 0
    private var receiver: BroadcastReceiver? = null
    private var shield: View? = null
    private val shieldTimeout = Runnable {
        if (running) fail(getString(R.string.call_fail_total_timeout, TOTAL_MS / 1000)) else {
            CallBridge.clearPending(this)
            ConfigRepository.get(this).lastCallResult = getString(R.string.call_fail_shield_timeout)
            removeShield()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            if (shield?.isAttachedToWindow != true) {
                fail(getString(R.string.call_fail_shield))
                return
            }
            val now = SystemClock.uptimeMillis()
            if (now - startedAt > TOTAL_MS) {
                fail(getString(R.string.call_fail_total_timeout, TOTAL_MS / 1000))
                return
            }
            // 已识别微信通话页，撤掉遮罩；不声称对方已接通。
            if (step == STEP_DONE) {
                succeed()
                return
            }
            if (now > stepDeadline) {
                fail(timeoutReason())
                return
            }
            val moved = runCatching { advance(now) }.getOrElse {
                fail(getString(R.string.call_fail_page_unavailable))
                false
            }
            if (!running) return
            handler.postDelayed(this, if (moved) STEP_GAP_MS else RETRY_GAP_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        registerKick()
        connected = receiver != null
        activeService = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != CallBridge.WECHAT_PKG) return

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            weChatEventSeen = true
            val name = event.className?.toString().orEmpty()
            if (name.startsWith("com.tencent.mm.")) weChatActivity = name
        }

        // 事件只负责"开始"。运行中不做任何页面操作，所有点击都由 tick 统一节奏
        if (!running) maybeStart()
    }

    override fun onInterrupt() {
        // 系统临时叫停无障碍（比如另一个服务抢窗口）：当前这一通就不再硬凑，留痕给设置页
        if (running) fail(getString(R.string.call_fail_interrupted))
        else { CallBridge.clearPending(this); removeShield() }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        if (activeService === this) activeService = null
        unregisterKick()
        if (running) fail(getString(R.string.call_fail_interrupted))
        finish()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        if (activeService === this) activeService = null
        unregisterKick()
        if (running) fail(getString(R.string.call_fail_interrupted))
        finish()
        super.onDestroy()
    }

    // ---- 启动 / 收尾 ----

    private fun registerKick() {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != CallBridge.ACTION_START_PENDING) return
                maybeStart()
            }
        }
        runCatching {
            // targetSdk 34：动态注册非系统广播必须带 NOT_EXPORTED，否则直接抛 SecurityException
            ContextCompat.registerReceiver(
                this,
                r,
                IntentFilter(CallBridge.ACTION_START_PENDING),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onSuccess { receiver = r }
    }

    private fun unregisterKick() {
        val r = receiver ?: return
        receiver = null
        runCatching { unregisterReceiver(r) }
    }

    private fun maybeStart() {
        if (running) return
        val name = CallBridge.consume(this) ?: return
        if (name.isBlank()) return

        val config = ConfigRepository.get(this)
        if (!config.wechatEnabled) {
            // 设置页可能刚把开关关掉：立即作废任务。
            CallBridge.clearPending(this)
            config.lastCallResult = getString(R.string.call_state_skip_disabled)
            removeShield()
            return
        }
        start(name)
    }

    private fun start(name: String) {
        if (shield?.isAttachedToWindow != true && !prepareShield()) {
            ConfigRepository.get(this).lastCallResult = getString(R.string.call_fail_shield)
            return
        }
        running = true
        busy = true
        remark = name
        step = STEP_WAIT_HOME
        startedAt = SystemClock.uptimeMillis()
        stepDeadline = startedAt + budget(STEP_WAIT_HOME)
        lastActStep = -1
        lastActAt = 0L
        scrollTries = 0
        resettingContacts = true
        backTries = 0
        lastBackAt = 0L
        sawWeChat = false
        weChatActivity = ""
        stableTicks = 0
        awayTicks = 0
        lastForegroundPkg = null
        weChatEventSeen = false
        handler.removeCallbacks(tick)
        reportStage()
        handler.postDelayed(tick, 200L)
    }

    private fun succeed() {
        if (!running) return
        ConfigRepository.get(this).lastCallResult =
            getString(R.string.call_state_call_screen, remark, stamp())
        finish()
    }

    /**
     * 降级出口：一律"只把微信留在前台"。
     * 不按返回、不清栈——老人看到微信还在，家里人来接手时不用重新点格子。
     */
    private fun fail(reason: String) {
        if (!running) return
        ConfigRepository.get(this).lastCallResult =
            getString(R.string.call_state_fail, reason, stamp())
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        runCatching {
            Speaker.init(applicationContext)
            Speaker.say(getString(R.string.speak_need_help))
        }
        finish()
    }

    private fun finish() {
        removeShield()
        running = false
        busy = false
        handler.removeCallbacks(tick)
        CallBridge.clearPending(this)
        step = STEP_WAIT_HOME
        remark = ""
        scrollTries = 0
        awayTicks = 0
        stableTicks = 0
        lastActStep = -1
    }

    // ---- 状态机 ----

    private fun advance(now: Long): Boolean {
        // 手机被切到别的应用：连续 3 次（约 1 秒）都不在微信就收手，绝不在别人家的应用里乱点。
        // 读不到根（pkg == null）说明页面正在切，这种不算"离开"，否则切页会被误判成失败。
        if (step != STEP_WAIT_HOME) {
            val pkg = foregroundRoot()?.packageName?.toString()
            when {
                pkg == null -> Unit
                pkg == CallBridge.WECHAT_PKG -> awayTicks = 0
                else -> {
                    awayTicks++
                    if (awayTicks >= 3) {
                        fail(getString(R.string.call_fail_left_wechat))
                    }
                    return false
                }
            }
        }

        if (step == lastActStep && now - lastActAt < DEBOUNCE_MS) return false

        return when (step) {
            STEP_WAIT_HOME -> stepWaitHome()
            STEP_CONTACTS -> stepClick(T_CONTACTS, STEP_CONTACT)
            STEP_CONTACT -> stepContact()
            STEP_CALL_MENU -> stepClick(T_CALL_MENU, STEP_VIDEO)
            STEP_VIDEO -> stepClick(T_VIDEO, STEP_VERIFY)
            STEP_VERIFY -> verifyCallScreen()
            else -> {
                succeed()
                true
            }
        }
    }

    /**
     * 等微信首页稳定。三个条件全满足才往下走：
     * 1) 前台窗口确实是微信；2) 底栏「通讯录」已经在树里（说明 tab 页渲染完了）；
     * 3) 连续两次读到微信（或至少收到过一次 WINDOW_STATE_CHANGED），排除旧窗口残留。
     */
    private fun stepWaitHome(): Boolean {
        val root = foregroundRoot() ?: return false
        val pkg = root.packageName?.toString()
        if (pkg != CallBridge.WECHAT_PKG) {
            if (sawWeChat && pkg != null) {
                fail(getString(R.string.call_fail_left_wechat))
                return false
            }
            lastForegroundPkg = pkg
            stableTicks = 0
            return false
        }
        sawWeChat = true
        if (pkg == lastForegroundPkg) stableTicks++ else {
            lastForegroundPkg = pkg
            stableTicks = 0
        }
        val needTicks = if (weChatEventSeen) 1 else 2
        if (stableTicks < needTicks) return false
        // 微信可能停在聊天/详情页；只点明确可见的页内返回按钮，不盲按系统返回退出微信。
        if (weChatActivity.contains("voip", ignoreCase = true) ||
            findNode(root, "挂断") != null || findNode(root, "取消通话") != null) {
            fail(getString(R.string.call_fail_already_calling))
            return false
        }
        if (findNode(root, T_CONTACTS) == null) {
            val now = SystemClock.uptimeMillis()
            if (backTries < 4 && now - lastBackAt >= 900L) {
                val back = findToolbarBack(root)
                if (back != null && clickUp(back)) {
                    backTries++
                    lastBackAt = now
                    ConfigRepository.get(this).recordNavigationAction(getString(R.string.navigation_wechat_back, stamp()))
                }
            }
            return false
        }
        goStep(STEP_CONTACTS)
        return true
    }

    /** 完整匹配按钮文字，点击最近的可点击容器。 */
    private fun stepClick(text: String, next: Int): Boolean {
        val root = foregroundRoot()?.takeIf { it.packageName?.toString() == CallBridge.WECHAT_PKG } ?: return false
        val node = findNode(root, text) ?: return false
        // 只有真的要动手了才记时间：页面还没渲染出来时不应该占用这条 300ms 的防抖窗口
        markAct()
        if (!clickUp(node)) return false
        goStep(next)
        return true
    }

    /**
     * 从当前可见项开始找，未找到则回顶部再向下查；次数和总时长均有上限。
     */
    private fun stepContact(): Boolean {
        val root = foregroundRoot()?.takeIf { it.packageName?.toString() == CallBridge.WECHAT_PKG } ?: return false

        val node = findContact(root, remark)
        if (node != null) {
            markAct()
            return if (clickUp(node)) {
                goStep(STEP_CALL_MENU)
                true
            } else {
                false
            }
        }

        val scroller = findScrollable(root)
        // 先回列表顶部，避免微信上次停在下半段导致前面的联系人永远找不到。
        if (resettingContacts && scroller != null) {
            if (scrollTries < MAX_SCROLL && scroller.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                scrollTries++
                markAct()
                return true
            }
            if (scrollTries >= MAX_SCROLL) {
                fail(getString(R.string.call_fail_contact_timeout, remark))
                return false
            }
            resettingContacts = false
            scrollTries = 0
        }

        if (scrollTries >= MAX_SCROLL) {
            fail(getString(R.string.call_fail_contact_missing, remark))
            return false
        }
        if (scroller == null) {
            // 连滚动容器都没有，说明根本没在通讯录页：不硬撑
            fail(getString(R.string.call_fail_not_contacts_page, remark))
            return false
        }
        scrollTries++
        markAct()
        if (!scroller.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            fail(getString(R.string.call_fail_contact_missing, remark))
            return false
        }
        // 返回 true 只表示"这一步做了动作"，翻页后要等渲染，用 STEP_GAP 的节奏再来
        return true
    }

    private fun goStep(next: Int) {
        step = next
        stepDeadline = SystemClock.uptimeMillis() + budget(next)
        reportStage()
    }

    private fun reportStage() {
        val description = getString(when (step) {
            STEP_WAIT_HOME -> R.string.call_stage_home
            STEP_CONTACTS -> R.string.call_stage_contacts
            STEP_CONTACT -> R.string.call_stage_person
            STEP_CALL_MENU -> R.string.call_stage_menu
            STEP_VIDEO -> R.string.call_stage_video
            STEP_VERIFY -> R.string.call_stage_verify
            else -> R.string.call_stage_submitted
        })
        ConfigRepository.get(this).lastCallResult = getString(R.string.call_state_stage, remark, description)
        shield?.findViewById<TextView>(R.id.dialingStage)?.text = description
    }

    private fun budget(s: Int): Long = when (s) {
        STEP_WAIT_HOME -> 10_000L
        STEP_CONTACTS -> 4_000L
        STEP_CONTACT -> 25_000L
        STEP_CALL_MENU -> 4_000L
        STEP_VERIFY -> 6_000L
        else -> 3_000L
    }

    private fun timeoutReason(): String = when (step) {
        STEP_WAIT_HOME -> getString(R.string.call_fail_home_timeout)
        STEP_CONTACTS -> getString(R.string.call_fail_contacts_timeout, T_CONTACTS)
        STEP_CONTACT -> getString(R.string.call_fail_contact_timeout, remark)
        STEP_CALL_MENU -> getString(R.string.call_fail_menu_timeout, T_CALL_MENU)
        STEP_VIDEO -> getString(R.string.call_fail_video_timeout, T_VIDEO)
        STEP_VERIFY -> getString(R.string.call_fail_verify_timeout)
        else -> getString(R.string.call_fail_unknown_step)
    }

    private fun markAct() {
        lastActStep = step
        lastActAt = SystemClock.uptimeMillis()
    }

    private fun stamp(): String =
        DateFormat.format("MM-dd HH:mm", System.currentTimeMillis()).toString()

    // ---- 节点操作 ----

    /**
     * 找文本节点。微信里同一个字会命中好几个节点（列表项、群名、搜索建议），
     * 只接受可见节点的完整文字或描述，不允许包含匹配。
     */
    private fun findNode(root: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 2000) {
            val node = queue.removeFirst()
            if (node.isVisibleToUser && node.isEnabled &&
                (node.text?.toString() == text || node.contentDescription?.toString() == text)) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.addLast(it) }
        }
        return null
    }

    private fun findContact(root: AccessibilityNodeInfo, name: String): AccessibilityNodeInfo? {
        val hits = root.findAccessibilityNodeInfosByText(name).orEmpty().filter { it.isVisibleToUser && it.isEnabled }
        // 只认完全相等：备注名"大儿子"绝不能命中"大儿子家"这种群聊
        return hits.firstOrNull { it.text?.toString() == name }
            ?: findNode(root, name)
    }

    /**
     * 文本节点本身几乎都不可点，真正能吃 ACTION_CLICK 的是上面的容器。
     * 从自身向上找最近的可点击容器；动作失败时不继续点更大的祖先容器。
     */
    private fun clickUp(node: AccessibilityNodeInfo): Boolean {
        if (node.packageName?.toString() != CallBridge.WECHAT_PKG) return false
        val expectedWindow = node.windowId
        var walk: AccessibilityNodeInfo? = node
        var guard = 0
        while (walk != null && guard < MAX_UP_LEVELS) {
            if (walk.packageName?.toString() != CallBridge.WECHAT_PKG || walk.windowId != expectedWindow) return false
            if (walk.isVisibleToUser && walk.isEnabled && walk.isClickable) {
                return walk.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            walk = walk.parent
            guard++
        }

        return false
    }

    /** 仅匹配微信左上角明确标注“返回”的可见按钮；不做坐标点击，也不把聊天文字当返回。 */
    private fun findToolbarBack(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val page = Rect()
        root.getBoundsInScreen(page)
        if (page.isEmpty) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 2000) {
            val node = queue.removeFirst()
            if (node.packageName?.toString() == CallBridge.WECHAT_PKG && node.isVisibleToUser && node.isEnabled &&
                node.contentDescription?.toString()?.trim() == "返回") {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                if (!bounds.isEmpty && bounds.centerX() < page.left + page.width() * 0.25f &&
                    bounds.centerY() < page.top + page.height() * 0.18f && page.contains(bounds)) return node
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.addLast(it) }
        }
        return null
    }

    /** 悬浮回家条可能成为活动窗口；只穿过自家悬浮层，绝不穿过其它应用操作后台微信。 */
    private fun foregroundRoot(): AccessibilityNodeInfo? {
        val layers = windows.orEmpty().sortedByDescending { it.layer }
        for (window in layers) {
            val root = window.root ?: continue
            val pkg = root.packageName?.toString()
            // 某些 MIUI 版本会把悬浮窗报告成应用窗口，按自家窗口标题精确识别。
            val ownOverlay = pkg == packageName &&
                (window.title?.toString() == "FamilyHomeReturnBar" ||
                    window.title?.toString() == "family-home-call" ||
                    window.title?.toString() == SHIELD_TITLE ||
                    window.type != AccessibilityWindowInfo.TYPE_APPLICATION)
            if (ownOverlay) continue
            if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION || window.isActive || window.isFocused) return root
        }
        return rootInActiveWindow
    }

    /** 只确认微信已进入可识别的通话页，不声称对方已接通。 */
    private fun verifyCallScreen(): Boolean {
        val root = foregroundRoot()?.takeIf { it.packageName?.toString() == CallBridge.WECHAT_PKG } ?: return false
        val callActivity = weChatActivity.startsWith("com.tencent.mm.plugin.voip.")
        val hasCallControls = findNode(root, "挂断") != null &&
            (findNode(root, "切换摄像头") != null || findNode(root, "切到语音通话") != null ||
                findNode(root, "等待对方接受邀请") != null)
        if (!callActivity && !hasCallControls) return false
        goStep(STEP_DONE)
        return true
    }

    private fun prepareShield(): Boolean {
        if (running || !connected) return false
        if (shield?.isAttachedToWindow == true) return true
        val manager = getSystemService(WindowManager::class.java) ?: return false
        val view = runCatching { LayoutInflater.from(this).inflate(R.layout.overlay_dialing, null) }.getOrNull() ?: return false
        view.findViewById<View>(R.id.dialingCancel).setOnClickListener { cancelAndGoHome() }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = SHIELD_TITLE
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val shown = runCatching { manager.addView(view, params) }.isSuccess
        if (!shown) {
            runCatching { manager.removeViewImmediate(view) }
            return false
        }
        shield = view
        // 无障碍遮罩不会让底下微信的无障碍节点消失，触摸却由遮罩接住。
        HomeBarService.setDialingCovered(true)
        handler.removeCallbacks(shieldTimeout)
        handler.postDelayed(shieldTimeout, 45_000L)
        return true
    }

    private fun removeShield() {
        handler.removeCallbacks(shieldTimeout)
        // 先恢复回家条，再拆掉唯一的取消入口。
        HomeBarService.setDialingCovered(false)
        val view = shield ?: return
        shield = null
        runCatching { getSystemService(WindowManager::class.java)?.removeViewImmediate(view) }
    }

    private fun cancelAndGoHome() {
        val config = ConfigRepository.get(this)
        config.lastCallResult = getString(R.string.call_state_cancelled)
        config.recordNavigationAction(getString(R.string.navigation_dialing_cancel, stamp()))
        finish()
        runCatching {
            startActivity(Intent(this, HomeActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            ))
        }
    }

    /** 广度优先找可滚动容器（微信通讯录是 RecyclerView，但类名不固定，只能看 isScrollable）。 */
    private fun findScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 400) {
            val node = queue.removeFirst()
            visited++
            if (node.isVisibleToUser && node.isScrollable) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                queue.addLast(child)
            }
        }
        return null
    }
}
