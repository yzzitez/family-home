package com.family.home

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.family.home.data.ConfigRepository
import com.family.home.data.Tile
import com.family.home.ui.TileView
import com.family.home.voice.Speaker
import java.io.File

/**
 * 唯一的首页。3 行 × 2 列，永不滚动。
 * 交互：第一次点 = 选中 + 播报；3 秒内再点同一格 = 执行。
 */
class HomeActivity : AppCompatActivity() {

    private lateinit var config: ConfigRepository
    private val tiles = ArrayList<TileView>()
    private val data = ArrayList<Tile>()

    private var pendingIndex = -1
    private var pendingAt = 0L
    private val confirmWindow = 3_000L

    private var settingsGesture: com.family.home.ui.SettingsHoldGesture? = null
    private var hintAt = 0L
    private var loadedWallpaper: String? = null
    private var wallpaperBitmap: android.graphics.Bitmap? = null
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        refreshImmersive()

        config = ConfigRepository.get(this)
        Speaker.init(this)

        val ids = intArrayOf(R.id.tile0, R.id.tile1, R.id.tile2, R.id.tile3, R.id.tile4, R.id.tile5)
        ids.forEachIndexed { i, id ->
            val v = findViewById<TileView>(id)
            tiles.add(v)
            v.setOnClickListener { onTileClick(i) }
        }

        settingsGesture = com.family.home.ui.SettingsHoldGesture(
            findViewById(R.id.homeBar), { clearPending() }, { openSettings() }
        )
        startHomeBar()
    }

    override fun onResume() {
        super.onResume()
        bind()
        bindWallpaper()
        clearPending()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 从别的页面或弹窗回来后，状态栏/导航键可能被系统重新显示，这里再藏一次。
        if (hasFocus) refreshImmersive()
    }

    /**
     * 只有把自己设成「默认桌面」时才全屏。
     * 不是默认桌面时把系统栏放回来并提示一句——否则老人会在别人的桌面上看到半截界面，
     * 却不知道是什么原因。
     */
    private fun refreshImmersive() {
        if (isDefaultLauncher()) {
            applyImmersive()
            return
        }
        showSystemBars()
        val now = SystemClock.uptimeMillis()
        if (now - hintAt > HINT_GAP_MS) {
            hintAt = now
            Toast.makeText(this, getString(R.string.home_not_default), Toast.LENGTH_LONG).show()
        }
    }

    /** 当前默认桌面是不是自己。resolveActivity + MATCH_DEFAULT_ONLY 拿到的就是系统真正会启动的那个。 */
    private fun isDefaultLauncher(): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = packageManager.resolveActivity(
            intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
        )
        resolved?.activityInfo?.packageName == packageName
    }.getOrDefault(false)

    private fun showSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.systemBars())
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    /**
     * 首页全屏：隐藏状态栏和底部导航键，只剩桌面本身。
     * Android 11+ 不允许永久隐藏，边缘上滑会临时露出，几秒后自动收回。
     */
    private fun applyImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.apply {
                hide(WindowInsets.Type.systemBars())
                systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                )
        }
    }

    private fun bind() {
        data.clear()
        data.addAll(config.tiles)
        tiles.forEachIndexed { i, v ->
            val t = data.getOrNull(i)
            if (t == null) {
                v.visibility = View.INVISIBLE
                return@forEachIndexed
            }
            v.visibility = View.VISIBLE
            v.bgColor = t.color
            v.label = t.label
            v.setPhoto(t.photoPath?.let { loadBitmap(it) })
            v.setIcon(if (t.kind == Tile.Kind.APP) loadIcon(t.pkg) else null)
            v.setTag(R.id.tile0, t.id)
        }
    }

    private fun bindWallpaper() {
        val file = config.wallpaperPath.takeIf { it.isNotEmpty() }?.let { File(it) }
        val key = file?.let { "${it.absolutePath}:${it.lastModified()}:${it.length()}" } ?: ""
        if (loadedWallpaper == key) return
        loadedWallpaper = key
        val image = findViewById<android.widget.ImageView>(R.id.homeWallpaper)
        val bitmap = file?.takeIf { it.exists() }?.let {
            runCatching { android.graphics.BitmapFactory.decodeFile(it.absolutePath) }.getOrNull()
        }
        image.setImageBitmap(bitmap)
        // 不手动 recycle 仍可能被渲染线程引用的旧图片，交给 GC 回收。
        wallpaperBitmap = bitmap
    }

    private fun loadBitmap(path: String): android.graphics.Bitmap? =
        runCatching { android.graphics.BitmapFactory.decodeFile(path) }.getOrNull()

    private fun loadIcon(pkg: String?): android.graphics.Bitmap? {
        if (pkg == null) return null
        return runCatching {
            val d = packageManager.getApplicationIcon(pkg)
            val w = d.intrinsicWidth.coerceAtLeast(1)
            val h = d.intrinsicHeight.coerceAtLeast(1)
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            d.setBounds(0, 0, w, h)
            d.draw(c)
            bmp
        }.getOrNull()
    }

    // ---- 电视式交互 ----

    private fun onTileClick(index: Int) {
        val now = SystemClock.uptimeMillis()
        if (pendingIndex == index && now - pendingAt <= confirmWindow) {
            execute(index)
            clearPending()
            return
        }
        select(index, now)
    }

    private fun select(index: Int, now: Long) {
        clearPending()
        pendingIndex = index
        pendingAt = now
        tiles.getOrNull(index)?.highlighted = true

        val t = data.getOrNull(index) ?: return
        val voice = t.voicePath?.let { File(it) }?.takeIf { it.exists() }
        val text = when (t.kind) {
            Tile.Kind.PERSON -> getString(R.string.speak_call_hint, t.label)
            else -> getString(R.string.speak_open, t.label)
        }
        Speaker.say(text, voice)

        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ clearPending() }, confirmWindow)
    }

    private fun clearPending() {
        pendingIndex = -1
        tiles.forEach { it.highlighted = false }
        handler.removeCallbacksAndMessages(null)
    }

    private fun execute(index: Int) {
        val t = data.getOrNull(index) ?: return
        vibrate()
        when (t.kind) {
            Tile.Kind.PERSON -> startWeChatCall(t)
            Tile.Kind.APP -> launchApp(t.pkg)
            Tile.Kind.GALLERY -> startActivity(Intent(this, GalleryActivity::class.java))
        }
    }

    private fun startWeChatCall(t: Tile) {
        val remark = t.wechatRemark
        if (!config.wechatEnabled || remark.isNullOrBlank()) {
            Speaker.say(getString(R.string.speak_need_help))
            return
        }
        Speaker.say(getString(R.string.speak_calling, t.label))
        com.family.home.access.CallBridge.request(this, remark)
    }

    private fun launchApp(pkg: String?) {
        if (pkg == null) return
        val i = packageManager.getLaunchIntentForPackage(pkg)
        if (i == null) {
            Speaker.say(getString(R.string.speak_need_help))
            Toast.makeText(this, getString(R.string.not_installed_toast), Toast.LENGTH_SHORT).show()
            return
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(i) }
    }

    private fun vibrate() {
        runCatching {
            val v = getSystemService(android.os.Vibrator::class.java)
            v?.vibrate(android.os.VibrationEffect.createOneShot(60, 120))
        }
    }

    override fun onPause() {
        settingsGesture?.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        settingsGesture?.cancel()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun openSettings() {
        clearPending()
        // 这里以前是裸 startActivity：主题/权限有问题时直接闪退，家属只会看到"点了没反应"。
        runCatching { startActivity(Intent(this, PinActivity::class.java)) }
            .onFailure { e ->
                Toast.makeText(
                    this,
                    getString(R.string.open_settings_failed, e.javaClass.simpleName + ": " + e.message),
                    Toast.LENGTH_LONG
                ).show()
            }
    }

    private fun startHomeBar() {
        val i = Intent(this, com.family.home.float.HomeBarService::class.java)
        ContextCompat.startForegroundService(this, i)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 首页上按返回什么也不做，避免老人退出到系统桌面
        clearPending()
    }

    private companion object {
        /** 「请设为默认桌面」这句提示的重复间隔，避免每次回首页都弹一遍。 */
        const val HINT_GAP_MS = 10_000L
    }
}
