package com.family.home

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.family.home.data.ConfigRepository
import com.family.home.data.Tile
import com.family.home.ui.TileView
import com.family.home.voice.Speaker
import java.io.File
import kotlin.math.roundToInt

/**
 * 唯一的首页。3 行 × 2 列，永不滚动。
 * 交互：第一次点 = 选中 + 播报；3 秒内再点同一格 = 执行。
 */
class HomeActivity : AppCompatActivity() {

    private lateinit var config: ConfigRepository
    private val tiles = ArrayList<TileView>()
    private val data = ArrayList<Tile>()

    private var pendingIndex = -1
    private var selectedIndex = -1
    private var selectedTileId: String? = null
    private var pendingAt = 0L
    private val confirmWindow = 3_000L

    private var loadedWallpaper: String? = null
    private var wallpaperBitmap: android.graphics.Bitmap? = null
    private var systemTop = 0
    private var systemBottom = 0
    private var systemLeft = 0
    private var systemRight = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        showStatusBar()

        config = ConfigRepository.get(this)
        bindSystemInsets()
        selectedTileId = savedInstanceState?.getString("selectedTileId")
        Speaker.init(this)

        val ids = intArrayOf(R.id.tile0, R.id.tile1, R.id.tile2, R.id.tile3, R.id.tile4, R.id.tile5)
        ids.forEachIndexed { i, id ->
            val v = findViewById<TileView>(id)
            tiles.add(v)
            v.setOnClickListener { onTileClick(i) }
        }

        startHomeBar()
    }

    override fun onResume() {
        super.onResume()
        reserveHomeBarSpace()
        bind()
        bindWallpaper()
        pendingIndex = -1
        selectedIndex = data.indexOfFirst { it.id == selectedTileId }
        tiles.forEachIndexed { index, tile -> tile.highlighted = index == selectedIndex }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("selectedTileId", selectedTileId)
        super.onSaveInstanceState(outState)
    }

    private fun reserveHomeBarSpace() {
        // 首页不再画第二条按钮，只留出与悬浮条等高的空间，避免挡住最下排卡片。
        val content = findViewById<View>(R.id.homeContent)
        val barHeight = (config.barHeightDp * resources.displayMetrics.density).roundToInt()
        content.setPadding(systemLeft, systemTop, systemRight, systemBottom + barHeight)
    }

    private fun bindSystemInsets() {
        val root = findViewById<View>(R.id.homeRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            // 壁纸不留顶边；仅卡片避开时间、电量、刘海和仍存在的系统导航栏。
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            systemTop = safe.top
            systemBottom = safe.bottom
            systemLeft = safe.left
            systemRight = safe.right
            val scrim = findViewById<View>(R.id.homeStatusScrim)
            scrim.layoutParams = scrim.layoutParams.apply { height = systemTop }
            reserveHomeBarSpace()
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) showStatusBar()
    }

    private fun showStatusBar() {
        // 时间、电量和信号始终可见；导航栏是否存在交给系统和配套模块处理。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.isStatusBarContrastEnforced = false
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.statusBars())
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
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
            v.kind = t.kind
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
            val w = d.intrinsicWidth.coerceAtLeast(192)
            val h = d.intrinsicHeight.coerceAtLeast(192)
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            if (d is android.graphics.drawable.AdaptiveIconDrawable) {
                // MIUI 会把应用图标先裁成圆角方块；改画原始前景、背景，再由卡片统一裁圆。
                val insetX = w / 4
                val insetY = h / 4
                listOfNotNull(d.background, d.foreground).forEach { layer ->
                    layer.setBounds(-insetX, -insetY, w + insetX, h + insetY)
                    layer.draw(c)
                }
            } else {
                d.setBounds(0, 0, w, h)
                d.draw(c)
            }
            bmp
        }.getOrNull()
    }

    // ---- 电视式交互 ----

    private fun onTileClick(index: Int) {
        val now = SystemClock.uptimeMillis()
        if (pendingIndex == index && now - pendingAt <= confirmWindow) {
            execute(index)
            pendingIndex = -1
            return
        }
        select(index, now)
    }

    private fun select(index: Int, now: Long) {
        tiles.forEach { it.highlighted = false }
        selectedIndex = index
        pendingIndex = index
        pendingAt = now
        tiles.getOrNull(index)?.highlighted = true

        val t = data.getOrNull(index) ?: return
        selectedTileId = t.id
        val voice = t.voicePath?.let { File(it) }?.takeIf { it.exists() }
        Speaker.say(t.label, voice)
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
        if (com.family.home.access.CallBridge.request(this, t.wechatRemark.orEmpty())) {
            Speaker.say(getString(R.string.speak_calling, t.label))
        }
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

    private fun startHomeBar() {
        val i = Intent(this, com.family.home.float.HomeBarService::class.java)
        ContextCompat.startForegroundService(this, i)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 首页上按返回什么也不做，避免老人退出到系统桌面
        pendingIndex = -1
    }

}
