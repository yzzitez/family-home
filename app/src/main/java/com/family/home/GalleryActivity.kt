package com.family.home

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlin.math.abs

/**
 * 全屏相册：最近 200 张，左右滑换图，点任意处回首页。
 *
 * 为什么不用 ViewPager：契约禁止新增依赖，而这里只有"上一张/下一张"两个动作，
 * GestureDetector 三十行就够了，还省掉 Fragment 那套生命周期。
 * 图片一律降采样，老人机内存经不起 4000 万像素原图。
 */
class GalleryActivity : AppCompatActivity() {

    private lateinit var image: ImageView
    private lateinit var emptyHint: TextView
    private lateinit var tapHint: TextView

    private val uris = ArrayList<Uri>()
    private var index = 0
    private var detector: GestureDetector? = null
    private var asked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_gallery)

        image = findViewById(R.id.galleryImage)
        emptyHint = findViewById(R.id.galleryEmpty)
        tapHint = findViewById(R.id.galleryHint)

        val g = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                // 点哪都回首页：老人最怕"屏幕亮着但不认路"
                finish()
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 == null) return false
                val dx = e1.x - e2.x
                val dy = e1.y - e2.y
                // 横向位移要够大、且明显大于纵向，避免斜着划也翻页
                if (abs(dx) < SWIPE_MIN || abs(dx) <= abs(dy)) return false
                step(if (dx > 0) 1 else -1)
                return true
            }
        })
        detector = g
    }

    /**
     * 在 Activity 层收全部触摸：图和文字都在手指下面，
     * 挂在某个 View 上会被子 View 抢走事件。手势只做"翻页/退出"，不拦系统手势。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        detector?.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        if (ensurePermission()) reload() else showEmpty()
    }

    override fun onDestroy() {
        setBitmap(null)
        detector = null
        super.onDestroy()
    }

    // ==================== 数据 ====================

    private fun reload() {
        uris.clear()
        runCatching {
            val projection = arrayOf(MediaStore.Images.Media._ID)
            val order = MediaStore.Images.Media.DATE_ADDED + " DESC"
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                order
            )?.use { c ->
                val idIndex = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                var count = 0
                while (c.moveToNext() && count < MAX_IMAGES) {
                    val id = c.getLong(idIndex)
                    uris.add(
                        ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            id
                        )
                    )
                    count++
                }
            }
        }
        if (uris.isEmpty()) showEmpty() else show(0)
    }

    /** 前后翻一页；到头就不动，不重解码当前这张。 */
    private fun step(delta: Int) {
        val next = index + delta
        if (next < 0 || next >= uris.size) return
        show(next)
    }

    private fun show(i: Int) {
        if (uris.isEmpty()) {
            showEmpty()
            return
        }
        index = i.coerceIn(0, uris.size - 1)
        val bmp = decode(uris[index], MAX_DIM)
        if (bmp == null) {
            // 这张读不出来（文件被删/格式怪），跳过它别卡在空白屏
            setBitmap(null)
            tapHint.text = getString(R.string.photo_fail)
            return
        }
        setBitmap(bmp)
        emptyHint.visibility = View.GONE
        tapHint.visibility = View.VISIBLE
        tapHint.text = getString(R.string.gallery_tap_hint)
    }

    private fun showEmpty() {
        setBitmap(null)
        emptyHint.visibility = View.VISIBLE
        // 空相册时也保留一句提示，点一下照样能回去
        tapHint.visibility = View.VISIBLE
        tapHint.text = getString(R.string.gallery_tap_hint)
    }

    /**
     * 换图时先把上一张大图回收。1600px 的图一张约 8MB，
     * 靠 GC 回收太慢，划十几张就可能 OOM。
     */
    private fun setBitmap(bmp: Bitmap?) {
        val old = (image.drawable as? BitmapDrawable)?.bitmap
        image.setImageBitmap(bmp)
        if (old != null && old !== bmp && !old.isRecycled) {
            runCatching { old.recycle() }
        }
    }

    // ==================== 图片解码 ====================

    private fun decode(uri: Uri, maxDim: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) {
            null
        } else {
            var sample = 1
            while (w / (sample * 2) >= maxDim && h / (sample * 2) >= maxDim) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }
    }.getOrNull()

    // ==================== 权限 ====================

    private fun mediaPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private fun ensurePermission(): Boolean {
        val perm = mediaPermission()
        if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) return true
        // 每进一次页面都弹权限框很烦，只在第一次问；被拒了就显示空相册
        if (!asked) {
            asked = true
            requestPermissions(arrayOf(perm), RC_MEDIA)
        }
        return false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != RC_MEDIA) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) reload() else showEmpty()
    }

    companion object {
        private const val RC_MEDIA = 201
        private const val MAX_IMAGES = 200
        private const val MAX_DIM = 1600
        private const val SWIPE_MIN = 80f
    }
}
