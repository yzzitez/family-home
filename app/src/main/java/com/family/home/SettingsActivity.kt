package com.family.home

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.system.Os
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import com.family.home.data.ConfigRepository
import com.family.home.data.Tile
import com.family.home.access.CallBridge
import com.family.home.access.WeChatCallService
import com.family.home.voice.Speaker
import com.family.home.voice.VoiceRecorder
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.roundToInt

/**
 * 家属设置：家人 / 应用 / 维护 / 诊断 四段，一屏滚动到底。
 *
 * 设计取舍：
 * - 所有输入框都是"改完即落盘"，没有保存按钮。家属改到一半被叫走也不会丢数据，
 *   代价是每次按键都写一次 SharedPreferences（apply 异步，够快）。
 * - 行是手动充气的，不用 RecyclerView。照片/录音这类异步结果回来时要整段重建，
 *   行数最多十来个，重建比维护 DiffUtil 稳。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var config: ConfigRepository
    private lateinit var personList: LinearLayout
    private lateinit var appList: LinearLayout

    private val recorder = VoiceRecorder()
    private val handler = Handler(Looper.getMainLooper())
    private val wallpaperExecutor = Executors.newSingleThreadExecutor()
    private val wallpaperLock = Any()
    @Volatile private var wallpaperActive = true
    private var wallpaperTask: Future<*>? = null

    /** 等系统结果回来时，要知道结果属于哪个格子。 */
    private var pendingTileId: String? = null
    private var captureFile: File? = null

    private var recording = false
    private var recordingTileId: String? = null
    private var micTileId: String? = null

    private val stopRecordTask = Runnable { finishRecord() }
    private val refreshDiag = object : Runnable {
        override fun run() {
            refreshDiagnostics()
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        config = ConfigRepository.get(this)
        reserveHomeBarSpace()
        Speaker.init(this)

        personList = findViewById(R.id.personList)
        appList = findViewById(R.id.appList)

        findViewById<Button>(R.id.addFamily).setOnClickListener { addFamily() }
        findViewById<Button>(R.id.maintainBtn).setOnClickListener { enterMaintain() }
        findViewById<Button>(R.id.restoreLauncherBtn).setOnClickListener { restoreLauncher() }
        findViewById<Button>(R.id.exportBtn).setOnClickListener { startExport() }
        findViewById<Button>(R.id.importBtn).setOnClickListener { startImport() }
        findViewById<Button>(R.id.wallpaperChooseBtn).setOnClickListener { pickWallpaper() }
        findViewById<Button>(R.id.wallpaperResetBtn).setOnClickListener { changeWallpaper(null) }
        findViewById<Button>(R.id.overlaySettingsBtn).setOnClickListener { openOverlaySettings() }
        findViewById<Button>(R.id.openGalleryBtn).setOnClickListener {
            openQuietly(Intent(this, GalleryActivity::class.java))
        }
        findViewById<Button>(R.id.speechTestBtn).setOnClickListener {
            Speaker.init(this)
            Speaker.say(getString(R.string.speech_test_sample))
            handler.postDelayed({ refreshDiagnostics() }, 1_000L)
        }
        findViewById<Button>(R.id.speechSettingsBtn).setOnClickListener {
            if (!openQuietly(Intent("com.android.settings.TTS_SETTINGS"))) {
                openQuietly(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        rebuildLists()
        bindDiag()
    }

    override fun onResume() {
        super.onResume()
        // 无障碍开关只能去系统设置里改，回来时刷新一下状态
        Speaker.init(this)
        handler.removeCallbacks(refreshDiag)
        bindDiag()
        // 从权限页面回来后立即恢复唯一的回家入口，避免授予权限后还要重开桌面。
        if (Settings.canDrawOverlays(this)) {
            runCatching {
                ContextCompat.startForegroundService(this, Intent(this, com.family.home.float.HomeBarService::class.java))
            }
        }
        handler.postDelayed(refreshDiag, 1_000L)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshDiag)
        super.onPause()
    }

    override fun onDestroy() {
        synchronized(wallpaperLock) { wallpaperActive = false }
        wallpaperTask?.cancel(true)
        wallpaperExecutor.shutdownNow()
        handler.removeCallbacksAndMessages(null)
        if (recording) {
            // 离开页面时不保留半截录音，避免下次误播
            runCatching { recorder.abort() }
            recording = false
            recordingTileId = null
        }
        super.onDestroy()
    }

    // ==================== 列表 ====================

    private fun rebuildLists() {
        personList.removeAllViews()
        appList.removeAllViews()
        val tiles = config.tiles
        tiles.filter { it.kind == Tile.Kind.PERSON }.forEach { personList.addView(buildPersonRow(it)) }
        tiles.filter { it.kind == Tile.Kind.APP }.forEach { appList.addView(buildAppRow(it)) }
    }

    private fun buildPersonRow(t: Tile): View {
        val row = layoutInflater.inflate(R.layout.item_person, personList, false)
        val photo = row.findViewById<ImageView>(R.id.personPhoto)
        val name = row.findViewById<EditText>(R.id.personName)
        val wechat = row.findViewById<EditText>(R.id.personWechat)

        val thumb = loadThumb(t.photoPath)
        if (thumb != null) {
            photo.setImageBitmap(thumb)
        } else {
            photo.setImageDrawable(null)
            photo.setBackgroundColor(t.color)
        }

        name.setText(t.label)
        wechat.setText(t.wechatRemark ?: "")

        name.addTextChangedListener(simpleWatcher { v ->
            updateTile(t.id) { it.copy(label = v.ifEmpty { getString(R.string.settings_section_family) }) }
        })
        wechat.addTextChangedListener(simpleWatcher { v ->
            updateTile(t.id) { it.copy(wechatRemark = v.ifEmpty { null }) }
        })

        row.findViewById<Button>(R.id.btnPickPhoto).setOnClickListener { pickPhoto(t.id) }
        row.findViewById<Button>(R.id.btnTakePhoto).setOnClickListener { takePhoto(t.id) }
        row.findViewById<Button>(R.id.btnRecord).setOnClickListener { toggleRecord(t.id) }
        row.findViewById<Button>(R.id.btnDelete).setOnClickListener { deletePerson(t.id) }
        return row
    }

    private fun buildAppRow(t: Tile): View {
        val row = layoutInflater.inflate(R.layout.item_app, appList, false)
        val label = row.findViewById<EditText>(R.id.appLabel)
        val pkg = row.findViewById<EditText>(R.id.appPkg)

        label.setText(t.label)
        pkg.setText(t.pkg ?: "")

        label.addTextChangedListener(simpleWatcher { v ->
            updateTile(t.id) { it.copy(label = v.ifEmpty { getString(R.string.settings_section_apps) }) }
        })
        pkg.addTextChangedListener(simpleWatcher { v ->
            updateTile(t.id) { it.copy(pkg = v.ifEmpty { null }) }
        })
        return row
    }

    /** 只改一个格子并把整份列表写回仓库，其他格子原样保留。 */
    private fun updateTile(id: String, block: (Tile) -> Tile) {
        config.tiles = config.tiles.map { if (it.id == id) block(it) else it }
    }

    private fun simpleWatcher(onChange: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            onChange(s?.toString()?.trim().orEmpty())
        }
    }

    // ==================== 家人增删 ====================

    private fun addFamily() {
        val personCount = config.tiles.count { it.kind == Tile.Kind.PERSON }
        // 底色按 DESIGN 第 1 节的四色轮换，避免两个邻居撞色
        val color = PERSON_COLORS[personCount % PERSON_COLORS.size]
        val id = "p" + System.currentTimeMillis()
        val tile = Tile(
            id = id,
            kind = Tile.Kind.PERSON,
            label = getString(R.string.settings_section_family),
            color = color
        )
        config.tiles = config.tiles + tile
        rebuildLists()
        toast(R.string.saving)
    }

    private fun deletePerson(id: String) {
        val tile = config.tiles.firstOrNull { it.id == id }
        config.tiles = config.tiles.filterNot { it.id == id }
        runCatching { File(config.photoDir(), "$id.jpg").delete() }
        runCatching { File(config.voiceDir(), "$id.m4a").delete() }
        tile?.photoPath?.let { runCatching { File(it).delete() } }
        tile?.voicePath?.let { runCatching { File(it).delete() } }
        if (recordingTileId == id) {
            handler.removeCallbacks(stopRecordTask)
            runCatching { recorder.abort() }
            recording = false
            recordingTileId = null
        }
        rebuildLists()
        toast(R.string.settings_deleted)
    }

    // ==================== 首页壁纸 ====================

    private fun pickWallpaper() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        if (!startForResultQuietly(intent, RC_WALLPAPER)) toast(R.string.wallpaper_failed)
    }

    /** null 表示恢复默认；串行执行，处理中禁止重复选择/重置。 */
    private fun changeWallpaper(uri: Uri?) {
        if (!wallpaperActive || wallpaperTask?.isDone == false) return
        setWallpaperButtonsEnabled(false)
        wallpaperTask = wallpaperExecutor.submit {
            val ok = if (uri == null) {
                runCatching {
                    synchronized(wallpaperLock) {
                        check(wallpaperActive && !Thread.currentThread().isInterrupted)
                        config.wallpaperPath = ""
                        // 默认背景已生效，遗留文件删除失败也不影响后续使用。
                        File(filesDir, "wallpaper.jpg").delete()
                    }
                    true
                }.getOrDefault(false)
            } else {
                saveWallpaper(uri)
            }
            handler.post {
                if (wallpaperActive && !isFinishing && !isDestroyed) {
                    setWallpaperButtonsEnabled(true)
                    toast(when {
                        !ok -> R.string.wallpaper_failed
                        uri == null -> R.string.wallpaper_reset_done
                        else -> R.string.wallpaper_saved
                    })
                }
            }
        }
    }

    private fun setWallpaperButtonsEnabled(enabled: Boolean) {
        findViewById<Button>(R.id.wallpaperChooseBtn).isEnabled = enabled
        findViewById<Button>(R.id.wallpaperResetBtn).isEnabled = enabled
    }

    private fun saveWallpaper(uri: Uri): Boolean {
        var bitmap: Bitmap? = null
        var temporary: File? = null
        return try {
            check(wallpaperActive && !Thread.currentThread().isInterrupted)
            val decoded = decodeSampled(uri, WALLPAPER_MAX_DIM) ?: return false
            bitmap = decoded
            check(wallpaperActive && !Thread.currentThread().isInterrupted)
            val staged = File.createTempFile("wallpaper_", ".tmp", filesDir)
            temporary = staged
            FileOutputStream(staged).use { output ->
                check(decoded.compress(Bitmap.CompressFormat.JPEG, 90, output))
                output.flush()
                output.fd.sync()
            }
            check(staged.length() > 0L)
            synchronized(wallpaperLock) {
                check(wallpaperActive && !Thread.currentThread().isInterrupted)
                val target = File(filesDir, "wallpaper.jpg")
                // 同一私有目录内 POSIX rename 原子替换；失败时保留原文件。
                Os.rename(staged.absolutePath, target.absolutePath)
                config.wallpaperPath = target.absolutePath
            }
            true
        } catch (_: Exception) {
            false
        } catch (_: OutOfMemoryError) {
            false
        } finally {
            bitmap?.recycle()
            temporary?.delete()
        }
    }

    // ==================== 照片 ====================

    private fun pickPhoto(tileId: String) {
        pendingTileId = tileId
        val i = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        if (!startForResultQuietly(i, RC_PICK)) toast(R.string.photo_fail)
    }

    private fun takePhoto(tileId: String) {
        pendingTileId = tileId
        // 相机只能往 FileProvider 的 Uri 里写，先落在 cache 再拷进 photos/
        val target = File(cacheDir, "capture_$tileId.jpg")
        captureFile = target
        val uri: Uri = runCatching {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", target)
        }.getOrElse {
            toast(R.string.photo_fail)
            return
        }
        val i = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        if (!startForResultQuietly(i, RC_CAPTURE)) toast(R.string.camera_missing)
    }

    /** 把任意图片 Uri 压成 720px 的 jpg 存进 photoDir，并写回格子。 */
    private fun savePhoto(uri: Uri, tileId: String): Boolean = runCatching {
        writePhoto(decodeSampled(uri, PHOTO_MAX_DIM), tileId)
    }.getOrDefault(false)

    /** 相机回来的是我们自己 cache 里的文件，直接按路径解码，不必再包成 Uri。 */
    private fun savePhotoFile(file: File, tileId: String): Boolean = runCatching {
        writePhoto(decodeSampledFile(file, PHOTO_MAX_DIM), tileId)
    }.getOrDefault(false)

    private fun writePhoto(bmp: Bitmap?, tileId: String): Boolean {
        if (bmp == null) return false
        val out = File(config.photoDir(), "$tileId.jpg")
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        updateTile(tileId) { it.copy(photoPath = out.absolutePath) }
        return true
    }

    private fun decodeSampled(uri: Uri, maxDim: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val sample = sampleSize(bounds.outWidth, bounds.outHeight, maxDim)
        if (sample == 0) {
            null
        } else {
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }
    }.getOrNull()

    private fun decodeSampledFile(file: File, maxDim: Int): Bitmap? = runCatching {
        if (!file.exists()) return@runCatching null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val sample = sampleSize(bounds.outWidth, bounds.outHeight, maxDim)
        if (sample == 0) {
            null
        } else {
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample }
            )
        }
    }.getOrNull()

    /** 按最长边返回 2 的幂采样率，极长图也限制解码内存；无效尺寸返回 0。 */
    private fun sampleSize(w: Int, h: Int, maxDim: Int): Int {
        if (w <= 0 || h <= 0 || maxDim <= 0) return 0
        var sample = 1
        val longest = maxOf(w, h).toLong()
        while (longest > maxDim.toLong() * sample) sample *= 2
        return sample
    }

    private fun loadThumb(path: String?): Bitmap? {
        if (path.isNullOrEmpty()) return null
        return runCatching {
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = 2 })
        }.getOrNull()
    }

    // ==================== 录音 ====================

    private fun toggleRecord(tileId: String) {
        if (recording && recordingTileId == tileId) {
            finishRecord()
            return
        }
        if (recording) {
            // 换人录，先把上一个收掉
            finishRecord()
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micTileId = tileId
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RC_MIC)
            return
        }
        startRecord(tileId)
    }

    private fun startRecord(tileId: String) {
        val out = File(config.voiceDir(), "$tileId.m4a")
        if (!recorder.start(this, out)) {
            toast(R.string.record_fail)
            return
        }
        recording = true
        recordingTileId = tileId
        toast(R.string.record_start)
        handler.postDelayed(stopRecordTask, 3_000L)
    }

    private fun finishRecord() {
        if (!recording) return
        handler.removeCallbacks(stopRecordTask)
        val id = recordingTileId
        runCatching { recorder.stop() }
        recording = false
        recordingTileId = null
        val out = if (id == null) null else File(config.voiceDir(), "$id.m4a")
        if (id != null && out != null && out.exists() && out.length() > 0) {
            updateTile(id) { it.copy(voicePath = out.absolutePath) }
            toast(R.string.record_done)
        } else {
            toast(R.string.record_fail)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != RC_MIC) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        val id = micTileId
        micTileId = null
        if (!granted) {
            toast(R.string.mic_denied)
            return
        }
        if (id != null) startRecord(id)
    }

    // ==================== 维护 ====================

    private fun openOverlaySettings() {
        // 优先进入本应用的悬浮窗授权页；MIUI 不支持直达时退到权限列表，再退应用详情。
        val opened = openQuietly(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) ||
            openQuietly(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) ||
            openQuietly(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        if (!opened) toast(R.string.overlay_settings_failed)
    }

    private fun reserveHomeBarSpace() {
        val scroll = findViewById<ScrollView>(R.id.settingsScroll)
        // 预留最大档高度，40→56→72dp 时页面不跳动，也不会让新变大的悬浮条盖住选项。
        val bottom = ((maxOf(72, config.barHeightDp) + 16) * resources.displayMetrics.density).roundToInt()
        scroll.setPadding(scroll.paddingLeft, scroll.paddingTop, scroll.paddingRight, bottom)
    }

    private fun enterMaintain() {
        config.maintainUntil = System.currentTimeMillis() + 10 * 60 * 1000L
        Speaker.say(getString(R.string.maintain_on))
        toast(R.string.maintain_on)
    }

    private fun restoreLauncher() {
        // 系统"主屏幕应用"设置页；个别 ROM 没有这个入口，退回设置首页让家属自己找
        if (!openQuietly(Intent(Settings.ACTION_HOME_SETTINGS))) {
            openQuietly(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun startExport() {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "family-home-config.json")
        }
        if (!startForResultQuietly(i, RC_EXPORT)) toast(R.string.export_fail)
    }

    private fun startImport() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        if (!startForResultQuietly(i, RC_IMPORT)) toast(R.string.import_fail)
    }

    private fun writeExport(uri: Uri?) {
        if (uri == null) return
        val ok = runCatching {
            contentResolver.openOutputStream(uri)?.use { it.write(config.exportJson().toByteArray()) }
            true
        }.getOrDefault(false)
        toast(if (ok) R.string.export_ok else R.string.export_fail)
    }

    private fun readImport(uri: Uri?) {
        if (uri == null) return
        val raw = runCatching {
            contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull()
        val ok = raw != null && config.importJson(raw)
        if (ok) {
            rebuildLists()
            bindDiag()
            toast(R.string.import_ok)
        } else {
            toast(R.string.import_fail)
        }
    }

    // ==================== 诊断 ====================

    private fun refreshDiagnostics() {
        val access = findViewById<TextView>(R.id.diagAccess)
        access.text = getString(when {
            !CallBridge.isServiceEnabled(this) -> R.string.access_off
            !WeChatCallService.connected -> R.string.access_disconnected
            else -> R.string.access_on
        })
        // 未开启时点一下就跳系统无障碍页，省得家属自己翻设置
        access.setOnClickListener { openQuietly(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }

        findViewById<TextView>(R.id.diagWxVersion).text = getString(R.string.wx_version, wxVersion())
        findViewById<TextView>(R.id.diagLastCall).text = getString(R.string.last_call, config.lastCallResult)
        val navigation = config.lastNavigationAction.ifEmpty { getString(R.string.navigation_none) }
        findViewById<TextView>(R.id.diagNavigation).text = getString(R.string.navigation_diagnostic, navigation)
        findViewById<TextView>(R.id.diagSpeech).text = getString(R.string.speech_status, Speaker.diagnostic(this))
    }

    private fun bindDiag() {
        reserveHomeBarSpace()
        refreshDiagnostics()
        val hideStatus = findViewById<SwitchCompat>(R.id.hideStatusSwitch)
        hideStatus.setOnCheckedChangeListener(null)
        hideStatus.isChecked = config.hideStatusBar
        hideStatus.setOnCheckedChangeListener { _, checked ->
            config.hideStatusBar = checked
            toast(R.string.saving)
        }
        val batteryTile = findViewById<SwitchCompat>(R.id.batteryTileSwitch)
        batteryTile.setOnCheckedChangeListener(null)
        batteryTile.isChecked = config.showBatteryTile
        batteryTile.setOnCheckedChangeListener { _, checked ->
            config.showBatteryTile = checked
            if (checked && config.tiles.none { it.kind == Tile.Kind.GALLERY || it.kind == Tile.Kind.BATTERY }) {
                toast(R.string.battery_no_gallery)
            } else toast(R.string.saving)
        }
        val sw = findViewById<SwitchCompat>(R.id.wechatSwitch)
        sw.setOnCheckedChangeListener(null)
        sw.isChecked = config.wechatEnabled
        sw.setOnCheckedChangeListener { _, checked ->
            config.wechatEnabled = checked
            toast(R.string.saving)
        }

        val group = findViewById<RadioGroup>(R.id.barHeightGroup)
        group.setOnCheckedChangeListener(null)
        group.check(
            when (config.barHeightDp) {
                40 -> R.id.bar40
                72 -> R.id.bar72
                else -> R.id.bar56
            }
        )
        group.setOnCheckedChangeListener { _, checkedId ->
            config.barHeightDp = when (checkedId) {
                R.id.bar40 -> 40
                R.id.bar72 -> 72
                else -> 56
            }
            reserveHomeBarSpace()
            toast(R.string.saving)
        }
    }

    private fun wxVersion(): String = runCatching {
        val info = packageManager.getPackageInfo(WECHAT_PKG, 0)
        info.versionName ?: "-"
    }.getOrDefault(getString(R.string.not_installed))

    // ==================== 系统回调 ====================

    // 打开系统文档选择器只有这一条老路径最稳（契约里的 ACTION_CREATE_DOCUMENT / OPEN_DOCUMENT）
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            RC_PICK -> {
                if (resultCode == Activity.RESULT_OK) {
                    val uri = data?.data
                    val id = pendingTileId
                    if (uri != null && id != null) {
                        val ok = savePhoto(uri, id)
                        if (ok) {
                            rebuildLists()
                            toast(R.string.saving)
                        } else {
                            toast(R.string.photo_fail)
                        }
                    }
                }
                pendingTileId = null
            }
            RC_CAPTURE -> {
                val id = pendingTileId
                val shot = captureFile
                if (resultCode == Activity.RESULT_OK && id != null && shot != null && shot.exists()) {
                    val ok = savePhotoFile(shot, id)
                    if (ok) {
                        rebuildLists()
                        toast(R.string.saving)
                    } else {
                        toast(R.string.photo_fail)
                    }
                }
                shot?.let { runCatching { it.delete() } }
                captureFile = null
                pendingTileId = null
            }
            RC_WALLPAPER -> if (resultCode == Activity.RESULT_OK) {
                val uri = data?.data
                if (uri != null) changeWallpaper(uri) else toast(R.string.wallpaper_failed)
            }
            RC_EXPORT -> if (resultCode == Activity.RESULT_OK) writeExport(data?.data)
            RC_IMPORT -> if (resultCode == Activity.RESULT_OK) readImport(data?.data)
        }
    }

    // ==================== 小工具 ====================

    private fun startForResultQuietly(intent: Intent, code: Int): Boolean =
        runCatching { startActivityForResult(intent, code) }.isSuccess

    private fun openQuietly(intent: Intent): Boolean =
        runCatching { startActivity(intent) }.isSuccess

    private fun toast(res: Int) {
        Toast.makeText(this, res, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val RC_PICK = 101
        private const val RC_CAPTURE = 102
        private const val RC_EXPORT = 103
        private const val RC_IMPORT = 104
        private const val RC_MIC = 105
        private const val RC_WALLPAPER = 106
        private const val WALLPAPER_MAX_DIM = 2048
        private const val WECHAT_PKG = "com.tencent.mm"

        /** 头像最多存 720px：老人桌面格子是 120dp，再大纯属浪费内存。 */
        private const val PHOTO_MAX_DIM = 720

        /** DESIGN §1 的四个家人底色，添加时按人数轮换。 */
        private val PERSON_COLORS = intArrayOf(
            0xFFFF6D00.toInt(),
            0xFF1565C0.toInt(),
            0xFF6A1B9A.toInt(),
            0xFF2E7D32.toInt()
        )
    }
}
