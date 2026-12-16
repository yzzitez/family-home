package com.family.home.access

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import com.family.home.R
import com.family.home.data.ConfigRepository

/**
 * 护栏。两个职责：
 * 1) 老人误拉通知栏 / 误进最近任务 → 直接 GLOBAL_ACTION_BACK 退回去；
 * 2) 微信来电 → 整屏盖一块"接听"绿块，点哪儿都接，角落留小字"挂断"。
 *
 * 维护模式（家属在设置页点"维护模式"后的 10 分钟）里一个字都不能拦：
 * 家属要下楼去装微信、要开权限，被自己的护栏弹回来会以为手机坏了。
 */
class GuardService : AccessibilityService() {

    private companion object {
        const val SYS_UI = "com.android.systemui"

        // 微信来电页的按钮文案，同 WeChatCallService：必须与微信 UI 原样匹配，不能进 strings.xml
        const val T_ACCEPT = "接听"
        const val T_DECLINE = "挂断"

        /** 退回首页的冷却时间：MIUI 的通知栏会连发一串事件，没有冷却会连按好几次返回。 */
        const val BACK_COOLDOWN_MS = 800L
        /** 事件去抖窗口。 */
        const val EVENT_DEBOUNCE_MS = 250L
        /** 绿块最长存活时间，兜底防止"通话结束但没收到事件"把屏幕一直糊住。 */
        const val OVERLAY_MAX_MS = 60_000L
        /** 找不到「接听」连续几次才撤绿块（1 次可能是页面正在切）。 */
        const val HIDE_AFTER_MISS = 2
        const val MAX_UP_LEVELS = 10

        /** 绿块底色，与首页"老三"那格的绿一致，老人一眼认得出是家里做的。 */
        val GREEN = 0xFF2E7D32.toInt()

        // 通知栏 / 最近任务的类名特征。AOSP 与 MIUI 各报一套，靠关键字覆盖，
        // 再用窗口类型（TYPE_NOTIFICATION）兜底，不依赖单一类名。
        val NOTIFICATION_HINTS = arrayOf(
            "NotificationShade", "NotificationPanel", "ShadeWindowView"
        )
        val RECENTS_HINTS = arrayOf("Recents", "RecentTasks", "Overview")
    }

    private val main = Handler(Looper.getMainLooper())

    private var overlay: View? = null
    private var overlayAt = 0L
    private var lastBackAt = 0L
    private var lastEventSig: String? = null
    private var lastEventAt = 0L
    private var callUiMiss = 0

    private val hideRunnable = Runnable { hideOverlay() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 服务重开时上个绿块肯定已经不在了，清掉引用防脏状态
        overlay = null
        callUiMiss = 0
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // 维护模式：一格都不拦、一层都不盖，连事件都不看
        if (ConfigRepository.get(this).isMaintainMode()) {
            hideOverlay()
            return
        }

        val pkg = event.packageName?.toString() ?: return
        // 自己的绿块也会产生事件，忽略，否则会自己拦自己
        if (pkg == packageName) return

        val now = SystemClock.uptimeMillis()
        val sig = "$pkg/${event.eventType}/${event.className}"
        if (sig == lastEventSig && now - lastEventAt < EVENT_DEBOUNCE_MS) return
        lastEventSig = sig
        lastEventAt = now

        if (pkg == CallBridge.WECHAT_PKG) {
            handleWeChat()
            return
        }

        if (pkg == SYS_UI) {
            if (isNotificationPanel(event)) {
                goBack()
                return
            }
        }

        if (looksLikeRecents(event)) {
            goBack()
            return
        }

        // 别的应用在前台，说明通话界面已经没了：把可能残留的绿块收掉
        if (overlay != null) hideOverlay()
    }

    override fun onInterrupt() {
        hideOverlay()
    }

    override fun onDestroy() {
        hideOverlay()
        main.removeCallbacks(hideRunnable)
        super.onDestroy()
    }

    // ---- 通知栏 / 最近任务 ----

    private fun isNotificationPanel(event: AccessibilityEvent): Boolean {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return false
        val cls = event.className?.toString().orEmpty()
        // 普通 StatusBar 的更新不是打开了通知面板；只在当前活动/焦点系统窗口确实为面板时返回。
        val roots = windows.orEmpty().filter { it.isActive || it.isFocused }.mapNotNull { it.root }.toMutableList()
        rootInActiveWindow?.let { roots.add(it) }
        for (root in roots) {
            if (root.packageName?.toString() != SYS_UI || !root.isVisibleToUser) continue
            val bounds = android.graphics.Rect()
            root.getBoundsInScreen(bounds)
            if (bounds.height() < resources.displayMetrics.heightPixels * 0.35f) continue
            val rootCls = root.className?.toString().orEmpty()
            if (NOTIFICATION_HINTS.any { rootCls.contains(it, ignoreCase = true) } ||
                (root.windowId == event.windowId && NOTIFICATION_HINTS.any { cls.contains(it, ignoreCase = true) })) return true
        }
        return false
    }

    /**
     * 最近任务：MIUI 报的是 launcher 的 RecentsActivity，AOSP 报 systemui，
     * 所以不按包名判断，只认类名关键字 + 窗口根节点的类名。
     */
    private fun looksLikeRecents(event: AccessibilityEvent): Boolean {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return false
        val cls = event.className?.toString().orEmpty()
        val roots = windows.orEmpty().filter { it.isActive || it.isFocused }.mapNotNull { it.root }.toMutableList()
        rootInActiveWindow?.let { roots.add(it) }
        for (root in roots) {
            if (!root.isVisibleToUser) continue
            val rootCls = root.className?.toString().orEmpty()
            if (RECENTS_HINTS.any { rootCls.contains(it, ignoreCase = true) } ||
                (root.windowId == event.windowId && RECENTS_HINTS.any { cls.contains(it, ignoreCase = true) })) return true
        }
        return false
    }

    private fun goBack() {
        val now = SystemClock.uptimeMillis()
        if (now - lastBackAt < BACK_COOLDOWN_MS) return
        lastBackAt = now
        if (runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }.getOrDefault(false)) {
            val stamp = android.text.format.DateFormat.format("MM-dd HH:mm:ss", System.currentTimeMillis()).toString()
            ConfigRepository.get(this).recordNavigationAction(getString(R.string.navigation_guard_back, stamp))
        }
    }

    // ---- 微信来电 ----

    private fun handleWeChat() {
        val accept = findCallButton(T_ACCEPT)
        val decline = findCallButton(T_DECLINE)
        // 来电页一定同时有「接听」和「挂断」。只命中一个多半是聊天记录里正好有这两个字，
        // 这时候盖整屏绿块会把老人锁死，所以必须两个都在才算来电。
        if (accept == null || decline == null) {
            // 不是来电页。当前挂着绿块说明来电结束了（对方挂断 / 已接起 / 老人自己接了）
            if (overlay != null) {
                callUiMiss++
                if (callUiMiss >= HIDE_AFTER_MISS) hideOverlay()
            }
            return
        }
        callUiMiss = 0
        showOverlay()
    }

    private fun showOverlay() {
        if (overlay != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return

        val root = FrameLayout(this).apply { setBackgroundColor(GREEN) }

        // 整屏都是接听区：老人不用瞄准，点哪儿都算
        val hit = TextView(this).apply {
            text = getString(R.string.accept_call)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 64f)
            gravity = Gravity.CENTER
            setOnClickListener { answerCall() }
        }
        root.addView(
            hit,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )

        // 角落小字「挂断」：家属能看见，老人基本碰不到（离拇指远、字小）
        val decline = TextView(this).apply {
            text = getString(R.string.decline_call)
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { declineCall() }
        }
        root.addView(
            decline,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            )
        )

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "family-home-call"
        }

        runCatching { wm.addView(root, lp) }
            .onSuccess {
                overlay = root
                overlayAt = SystemClock.uptimeMillis()
                callUiMiss = 0
                main.removeCallbacks(hideRunnable)
                main.postDelayed(hideRunnable, OVERLAY_MAX_MS)
            }
    }

    private fun hideOverlay() {
        main.removeCallbacks(hideRunnable)
        val v = overlay ?: return
        overlay = null
        overlayAt = 0L
        callUiMiss = 0
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        runCatching { wm?.removeView(v) }
    }

    private fun answerCall() {
        // 点绿块 = 点微信里的「接听」。节点不能跨页面缓存，每次现找
        if (clickWeChatNode(T_ACCEPT)) {
            hideOverlay()
        } else {
            // 没点中就把绿块留着，老人还能再按一次；60 秒兜底自动撤
            callUiMiss = 0
        }
    }

    private fun declineCall() {
        clickWeChatNode(T_DECLINE)
        hideOverlay()
    }

    // ---- 微信节点查找 ----

    /** 微信可能在多个窗口里（通话页是独立 window），所以把每个微信窗口的根都拿出来找。 */
    private fun weChatRoots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val ws = windows
        if (ws != null) {
            for (w in ws) {
                val root = runCatching { w.root }.getOrNull() ?: continue
                if (root.packageName?.toString() == CallBridge.WECHAT_PKG) out.add(root)
            }
        }
        if (out.isEmpty()) {
            val active = rootInActiveWindow
            if (active != null && active.packageName?.toString() == CallBridge.WECHAT_PKG) {
                out.add(active)
            }
        }
        return out
    }

    /**
     * 只认"按钮级"命中：文本完全相等，或 contentDescription 里含这几个字（微信的无障碍描述形如
     * "接听，双击接听"）。不用"文本包含"兜底——聊天记录里出现「接听」两个字就会误判成来电。
     */
    private fun findCallButton(text: String): AccessibilityNodeInfo? {
        for (root in weChatRoots()) {
            val hits = root.findAccessibilityNodeInfosByText(text).orEmpty()
            hits.firstOrNull { it.text?.toString()?.trim() == text }?.let { return it }
            hits.firstOrNull { it.contentDescription?.toString()?.contains(text) == true }
                ?.let { return it }
        }
        return null
    }

    private fun clickWeChatNode(text: String): Boolean {
        val node = findCallButton(text) ?: return false
        var cur: AccessibilityNodeInfo? = node
        var guard = 0
        while (cur != null && guard < MAX_UP_LEVELS) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
            guard++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density + 0.5f).toInt()
}
