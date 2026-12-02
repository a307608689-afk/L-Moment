package com.lmcamera.app

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.AttributeSet
import android.util.LruCache
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

/**
 * 「极致一瞬」RAW 相册：全屏暗色网格，只列系统媒体库中扩展名属于 RAW 的图片。
 *
 * - 权限：Android 13+ 用 READ_MEDIA_IMAGES，低版本 READ_EXTERNAL_STORAGE；无权限时回调
 *   [Callback.onRequestPermission] 由宿主请求，结果经 [onPermissionResult] 回灌。
 * - 缩略图：API 29+ 用 ContentResolver.loadThumbnail（多数设备 DNG 有内嵌预览），低版本走
 *   MediaStore 缩略图；异步加载 + LruCache，RecyclerView 复用用 tag 防错位。
 * - 兜底：系统未索引的 RAW（如相机卡拷入的 CR3/NEF）查不到时，底部「从文件选择 RAW」走
 *   宿主原有的文件选择器。
 */
class RawGalleryView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    interface Callback {
        fun onPicked(uri: Uri)
        fun onClose()
        fun onPickFromFile()
        fun onRequestPermission()
    }

    var callback: Callback? = null

    private lateinit var topBar: View
    private lateinit var bottom: View
    private lateinit var grid: RecyclerView
    private lateinit var emptyView: View
    private lateinit var countView: TextView

    private val items = ArrayList<RawItem>()
    private val adapter = Adapter()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val thumbExecutor = Executors.newFixedThreadPool(3)
    private val queryExecutor = Executors.newSingleThreadExecutor()
    private val thumbCache = LruCache<Long, Bitmap>(48 * 1024 * 1024)

    private data class RawItem(val id: Long, val uri: Uri, val name: String, val dateTaken: Long)

    private val rawExts = listOf(
        ".cr2", ".cr3", ".nef", ".nrw", ".arw", ".dng", ".raf",
        ".orf", ".rw2", ".pef", ".srw", ".sr2", ".3fr", ".x3f", ".iiq"
    )

    init {
        LayoutInflater.from(context).inflate(R.layout.view_raw_gallery, this, true)
        topBar = findViewById(R.id.rawGalleryTopBar)
        bottom = findViewById(R.id.rawGalleryBottom)
        grid = findViewById(R.id.rawGalleryGrid)
        emptyView = findViewById(R.id.rawGalleryEmpty)
        countView = findViewById(R.id.rawGalleryCount)
        grid.layoutManager = GridLayoutManager(context, 3)
        grid.adapter = adapter
        grid.itemAnimator = null

        findViewById<View>(R.id.rawGalleryClose).setOnClickListener { callback?.onClose() }
        val pickFile = findViewById<TextView>(R.id.rawGalleryPickFile)
        pickFile.setOnClickListener { callback?.onPickFromFile() }
        GlassPressFeedback.attach(pickFile)

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            topBar.setPadding(topBar.paddingLeft, top + dp(16f).toInt(), topBar.paddingRight, topBar.paddingBottom)
            bottom.setPadding(bottom.paddingLeft, bottom.paddingTop, bottom.paddingRight, navBottom + dp(20f).toInt())
            insets
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    fun show() {
        visibility = View.VISIBLE
        val h = if (height > 0) height.toFloat() else resources.displayMetrics.heightPixels.toFloat()
        translationY = h * 0.10f
        alpha = 0f
        scaleX = 0.96f
        scaleY = 0.96f
        animate().translationY(0f).alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(270).setInterpolator(DecelerateInterpolator(1.4f)).start()
        // 每次打开都重新查询，保证刚拍/刚导入的 RAW 实时出现（后台线程 + 缩略图缓存，几乎无感）
        ensurePermissionAndLoad()
    }

    fun hide(onEnd: (() -> Unit)? = null) {
        animate().alpha(0f).translationY(dp(36f)).setDuration(180)
            .withEndAction {
                visibility = View.GONE
                onEnd?.invoke()
            }.start()
    }

    fun onPermissionResult(granted: Boolean) {
        if (granted) loadItems() else showEmpty("需要相册权限才能筛选 RAW")
    }

    // ------------------------------------------------------------------
    private fun ensurePermissionAndLoad() {
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
        else Manifest.permission.READ_EXTERNAL_STORAGE
        val granted = ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        if (granted) loadItems() else {
            emptyView.visibility = View.VISIBLE
            countView.text = "等待相册权限"
            callback?.onRequestPermission()
        }
    }

    private fun loadItems() {
        emptyView.visibility = View.GONE
        countView.text = "正在读取…"
        queryExecutor.execute {
            val list = queryRaw()
            mainHandler.post {
                items.clear()
                items.addAll(list)
                adapter.notifyDataSetChanged()
                if (list.isEmpty()) showEmpty("未找到 RAW 文件")
                else countView.text = "共 ${list.size} 个 RAW"
                updateSpanCount()
            }
        }
    }

    private fun showEmpty(msg: String) {
        emptyView.visibility = View.VISIBLE
        countView.text = msg
    }

    private fun updateSpanCount() {
        val lm = grid.layoutManager as? GridLayoutManager ?: return
        val w = if (width > 0) width else resources.displayMetrics.widthPixels
        val cols = (w / resources.displayMetrics.density / 118f).toInt().coerceIn(3, 6)
        if (lm.spanCount != cols) lm.spanCount = cols
    }

    private fun queryRaw(): List<RawItem> {
        val out = ArrayList<RawItem>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN
        )
        try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection, null, null,
                "${MediaStore.Images.Media.DATE_TAKEN} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val dateCol = c.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
                while (c.moveToNext()) {
                    val name = c.getString(nameCol) ?: continue
                    val lower = name.lowercase()
                    if (rawExts.none { lower.endsWith(it) }) continue
                    val id = c.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    val date = if (dateCol >= 0) c.getLong(dateCol) else 0L
                    out.add(RawItem(id, uri, name, date))
                }
            }
        } catch (t: Throwable) {
            DiagLog.e("Extreme", "RAW 相册查询失败", t)
        }
        return out
    }

    private fun loadThumb(item: RawItem, iv: ImageView) {
        val cached = thumbCache.get(item.id)
        if (cached != null) {
            iv.setImageBitmap(cached)
            return
        }
        thumbExecutor.execute {
            val bmp = try {
                if (Build.VERSION.SDK_INT >= 29) {
                    context.contentResolver.loadThumbnail(item.uri, Size(320, 320), null)
                } else {
                    @Suppress("DEPRECATION")
                    MediaStore.Images.Thumbnails.getThumbnail(
                        context.contentResolver, item.id,
                        MediaStore.Images.Thumbnails.MINI_KIND, null
                    )
                }
            } catch (t: Throwable) {
                null
            }
            if (bmp != null) thumbCache.put(item.id, bmp)
            mainHandler.post {
                if (iv.tag == item.id) {
                    if (bmp != null) iv.setImageBitmap(bmp)
                }
            }
        }
    }

    // ------------------------------------------------------------------
    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.raw_gallery_item, parent, false)
            return Holder(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.name.text = item.name
            holder.image.tag = item.id
            holder.image.setImageBitmap(null)
            loadThumb(item, holder.image)
            holder.itemView.setOnClickListener { callback?.onPicked(item.uri) }
        }
    }

    private class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val image: ImageView = v.findViewById(R.id.rawItemImage)
        val name: TextView = v.findViewById(R.id.rawItemName)
    }
}
