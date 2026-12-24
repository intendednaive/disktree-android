package com.example.disktree

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.storage.StorageManager
import rikka.shizuku.Shizuku
import java.io.BufferedInputStream
import java.io.DataInputStream
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.format.Formatter
import android.view.*
import android.widget.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.graphics.drawable.Drawable
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.util.LruCache
import android.util.Size
import android.text.format.DateFormat
import android.webkit.MimeTypeMap
import java.util.concurrent.Executors
import java.io.File
import java.nio.file.Files
import kotlin.concurrent.thread

fun mimeOf(f: File) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"

class Node(val file: File, val parent: Node?, var isDir: Boolean = file.isDirectory) {
    var size = 0L
    var count = 0
    var modified = 0L
    var label: String = file.name
    var icon: Drawable? = null
    var pkg: String? = null
    val children = mutableListOf<Node>()
}

class MainActivity : Activity() {
    companion object { var service: IFiles? = null }

    private var root: Node? = null
    private var view: Node? = null
    private var appsRoot: Node? = null
    private var scanning = false
    private var rows = listOf<Pair<Node, Int>>()
    private val expanded = HashSet<Node>()
    private val thumbs = LruCache<String, Bitmap>(150)
    private val loader = Executors.newSingleThreadExecutor()
    private lateinit var title: TextView
    private lateinit var list: ListView

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(i: Int) = rows[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: View?, p: ViewGroup): View {
            val row = old as? Row ?: Row()
            val (n, depth) = rows[i]
            val total = n.parent?.size ?: n.size
            val pct = if (total > 0) (n.size * 100 / total).toInt() else 0
            row.setPadding(24 + depth.coerceAtMost(8) * 36, 12, 24, 12)
            val arrow = if (!n.isDir) "" else if (n in expanded) "▼ " else "▶ "
            row.name.text = arrow + n.label
            row.info.text = "${fmt(n.size)} · $pct%" +
                (if (n.isDir && n.count > 0) " · ${n.count} files" else "") +
                (if (n.modified > 0) "\nLast modified: " + DateFormat.format("dd MMM yyyy, HH:mm", n.modified) else "")
            row.bar.progress = pct
            thumbnail(row.image, n)
            return row
        }
    }

    inner class Row : LinearLayout(this@MainActivity) {
        val image = ImageView(context)
        val name = TextView(context).apply { textSize = 15f }
        val info = TextView(context).apply { textSize = 12f }
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
        init {
            gravity = Gravity.CENTER_VERTICAL
            addView(image, LayoutParams(110, 110).apply { marginEnd = 24 })
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                addView(name); addView(info); addView(bar, LayoutParams(-1, -2))
            }, LayoutParams(0, -2, 1f))
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        title = TextView(this).apply { textSize = 15f; setPadding(32, 24, 32, 24) }
        list = ListView(this)
        list.adapter = adapter
        val bar = LinearLayout(this)
        fun button(text: String, action: () -> Unit) = bar.addView(
            Button(this).apply { this.text = text; setOnClickListener { action() } },
            LinearLayout.LayoutParams(0, -2, 1f))
        button("Rescan") { scan() }
        button("Deep Scan") { deepScan() }
        button("Folders") { root?.let { open(it) } }
        button("Apps") { showApps() }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(title); addView(bar); addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        list.setOnItemClickListener { _, _, i, _ ->
            val n = rows[i].first
            if (n.isDir) { if (!expanded.remove(n)) expanded.add(n); refresh() }
            else if (n.pkg == null) openFile(n)
        }
        list.setOnItemLongClickListener { _, _, i, _ ->
            val n = rows[i].first
            val pkg = n.pkg
            if (pkg != null) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
            else if (n.parent != null) confirmDelete(n)
            true
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasAccess()) { if (root == null) scan() }
        else {
            title.text = "Allow file access, then come back. (Tap Rescan to ask again.)"
            askAccess()
        }
    }

    private fun hasAccess() =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private var asked = false
    private fun askAccess(force: Boolean = false) {
        if (asked && !force) return
        asked = true
        if (Build.VERSION.SDK_INT >= 30) startActivity(Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        else requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
    }

    private fun fmt(s: Long) = Formatter.formatFileSize(this, s)

    private fun open(n: Node) {
        view = n
        expanded.add(n)
        refresh()
        list.setSelection(0)
    }

    private fun refresh() {
        val v = view ?: return
        val out = ArrayList<Pair<Node, Int>>()
        fun add(n: Node, depth: Int) {
            out.add(n to depth)
            if (n in expanded) n.children.sortedByDescending { it.size }.forEach { add(it, depth + 1) }
        }
        add(v, 0)
        rows = out
        val disk = StatFs(Environment.getExternalStorageDirectory().path)
        title.text = "Total ${fmt(v.size)} · Free ${fmt(disk.availableBytes)} of ${fmt(disk.totalBytes)}"
        adapter.notifyDataSetChanged()
    }

    private fun clear(message: String) {
        root = null; view = null; rows = emptyList(); expanded.clear()
        adapter.notifyDataSetChanged()
        title.text = message
    }

    private fun scan() {
        if (!hasAccess()) return askAccess(true)
        if (scanning) return
        scanning = true
        appsRoot = null
        clear("Scanning… this can take a few minutes")
        thread {
            val r = Node(Environment.getExternalStorageDirectory(), null)
            r.label = "Internal storage"
            walk(r)
            runOnUiThread { scanning = false; root = r; open(r) }
        }
    }

    private fun walk(n: Node) {
        n.modified = n.file.lastModified()
        if (!n.isDir) { n.size = n.file.length(); n.count = 1; return }
        for (f in n.file.listFiles() ?: return) {
            if (Files.isSymbolicLink(f.toPath())) continue
            val c = Node(f, n)
            walk(c)
            n.children.add(c)
            n.size += c.size
            n.count += c.count
        }
    }

    private fun thumbnail(image: ImageView, n: Node) {
        val key = n.file.path + n.modified
        image.tag = key
        val type = mimeOf(n.file)
        val cached = thumbs.get(key)
        if (n.icon != null) return image.setImageDrawable(n.icon)
        if (cached != null) return image.setImageBitmap(cached)
        if (n.isDir) return image.setImageResource(R.drawable.folder)
        val ext = n.file.extension.lowercase()
        image.setImageBitmap(typeIcon(ext))
        val video = type.startsWith("video")
        val own = video || type.startsWith("image") || type.startsWith("audio") || ext == "apk" || ext == "pdf"
        if (!own) return
        loader.execute {
            if (image.tag != key) return@execute
            val bmp = runCatching {
                when {
                    ext == "apk" -> apkIcon(n.file)
                    ext == "pdf" -> pdfPage(n.file)
                    type.startsWith("audio") -> albumArt(n.file)
                    else -> load(n.file, video)
                }
            }.getOrNull() ?: return@execute
            thumbs.put(key, bmp)
            runOnUiThread { if (image.tag == key) image.setImageBitmap(bmp) }
        }
    }

    private val typeIcons = HashMap<String, Bitmap>()
    private fun typeIcon(ext: String) = typeIcons.getOrPut(ext) {
        val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.LTGRAY
        c.drawRect(16f, 4f, 80f, 92f, paint)
        paint.color = Color.WHITE
        c.drawRect(19f, 7f, 77f, 89f, paint)
        paint.color = Color.parseColor(when (ext) {
            "doc", "docx", "txt" -> "#1E5AA8"
            "xls", "xlsx", "csv" -> "#1D7A46"
            "ppt", "pptx" -> "#C4511F"
            "pdf" -> "#C62828"
            "zip", "rar", "7z" -> "#8D6E00"
            "mp3", "m4a", "wav", "flac", "ogg" -> "#7B1FA2"
            else -> "#546E7A"
        })
        c.drawRect(8f, 48f, 88f, 78f, paint)
        paint.color = Color.WHITE
        paint.textSize = 22f
        paint.textAlign = Paint.Align.CENTER
        c.drawText(ext.take(4).uppercase(), 48f, 71f, paint)
        bmp
    }

    private fun apkIcon(f: File): Bitmap? {
        val info = packageManager.getPackageArchiveInfo(f.path, 0)?.applicationInfo ?: return null
        info.sourceDir = f.path
        info.publicSourceDir = f.path
        val icon = info.loadIcon(packageManager)
        val bmp = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, 160, 160)
        icon.draw(Canvas(bmp))
        return bmp
    }

    private fun descriptor(f: File) =
        if (isPrivate(f)) service!!.open(f.path)
        else ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)

    private fun albumArt(f: File): Bitmap? = descriptor(f).use { fd ->
        val m = MediaMetadataRetriever()
        try {
            m.setDataSource(fd.fileDescriptor)
            m.embeddedPicture?.let {
                val o = BitmapFactory.Options().apply { inSampleSize = 4 }
                BitmapFactory.decodeByteArray(it, 0, it.size, o)
            }
        } finally { m.release() }
    }

    private fun pdfPage(f: File): Bitmap = PdfRenderer(descriptor(f)).use { pdf ->
        pdf.openPage(0).use { page ->
            val bmp = Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bmp
        }
    }

    private fun load(f: File, video: Boolean): Bitmap? {
        if (!isPrivate(f)) return if (video) ThumbnailUtils.createVideoThumbnail(f, Size(160, 160), null)
            else ThumbnailUtils.createImageThumbnail(f, Size(160, 160), null)
        val s = service ?: return null
        if (video) return s.open(f.path).use { fd ->
            val m = MediaMetadataRetriever()
            try { m.setDataSource(fd.fileDescriptor); m.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160) }
            finally { m.release() }
        }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        s.open(f.path).use { BitmapFactory.decodeFileDescriptor(it.fileDescriptor, null, o) }
        o.inSampleSize = maxOf(1, minOf(o.outWidth, o.outHeight) / 160)
        o.inJustDecodeBounds = false
        return s.open(f.path).use { BitmapFactory.decodeFileDescriptor(it.fileDescriptor, null, o) }
    }

    private fun openFile(n: Node) {
        val uri = Uri.Builder().scheme("content").authority("$packageName.files").path(n.file.path).build()
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeOf(n.file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(intent, "Open with")) }
            .onFailure { toast("No app can open this file") }
    }

    private fun confirmDelete(n: Node) {
        AlertDialog.Builder(this)
            .setTitle("Delete permanently?")
            .setMessage("${n.file.path}\n${fmt(n.size)}" +
                if (isPrivate(n.file)) "\n\nWARNING: this is app data. Deleting it can break the app or lose saves and chats." else "")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                if (remove(n.file)) {
                    n.parent?.children?.remove(n)
                    var p = n.parent
                    while (p != null) { p.size -= n.size; p.count -= n.count; p = p.parent }
                    refresh()
                } else { toast("Couldn't delete everything, rescanning"); scan() }
            }.show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun isPrivate(f: File) = listOf("data", "obb").any {
        val base = "${Environment.getExternalStorageDirectory()}/Android/$it"
        f.path == base || f.path.startsWith("$base/")
    }

    private fun remove(f: File) =
        if (isPrivate(f)) runCatching { service!!.delete(f.path) }.getOrDefault(false)
        else f.deleteRecursively()

    private fun showApps() {
        appsRoot?.let { return open(it) }
        val ops = getSystemService(AppOpsManager::class.java)
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName)
        if (mode != AppOpsManager.MODE_ALLOWED) {
            toast("Turn on Usage access for DiskTree, then tap Apps again")
            return startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        toast("Reading app sizes…")
        thread {
            val stats = getSystemService(StorageStatsManager::class.java)
            val top = Node(File("Apps"), null, true)
            for (a in packageManager.getInstalledApplications(0)) runCatching {
                val q = stats.queryStatsForPackage(StorageManager.UUID_DEFAULT, a.packageName, android.os.Process.myUserHandle())
                val app = Node(File(a.packageName), top, true)
                app.label = a.loadLabel(packageManager).toString()
                app.icon = a.loadIcon(packageManager)
                app.pkg = a.packageName
                listOf("App" to q.appBytes, "Data" to maxOf(0L, q.dataBytes - q.cacheBytes), "Cache" to q.cacheBytes).forEach { (name, bytes) ->
                    app.children.add(Node(File(name), app, false).also { it.size = bytes; it.pkg = a.packageName; it.icon = app.icon })
                }
                app.size = app.children.sumOf { it.size }
                top.children.add(app)
            }
            top.size = top.children.sumOf { it.size }
            runOnUiThread { appsRoot = top; open(top) }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName, b: IBinder) { service = IFiles.Stub.asInterface(b); readPrivate() }
        override fun onServiceDisconnected(n: ComponentName) { service = null }
    }

    private fun deepScan() {
        if (root == null || scanning) return toast("Wait for the normal scan to finish")
        if (!Shizuku.pingBinder()) return toast("Start the Shizuku app first")
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            toast("Allow the request, then tap Deep again")
            return Shizuku.requestPermission(2)
        }
        if (service != null) return readPrivate()
        Shizuku.bindUserService(Shizuku.UserServiceArgs(ComponentName(packageName, UserService::class.java.name))
            .daemon(false).processNameSuffix("files").version(2), connection)
    }

    private fun child(p: Node, name: String, dir: Boolean) =
        p.children.find { it.file.name == name }
            ?: Node(File(p.file, name), p, dir).also { p.children.add(it) }

    private fun total(n: Node) {
        if (!n.isDir) return
        n.children.forEach { total(it) }
        n.size = n.children.sumOf { it.size }
        n.count = n.children.sumOf { it.count }
        n.modified = maxOf(n.modified, n.children.maxOfOrNull { it.modified } ?: 0L)
    }

    private fun readPrivate() {
        val s = service ?: return
        val r = root ?: return
        if (scanning) return
        scanning = true
        clear("Deep scanning Android/data and Android/obb…")
        thread {
            val android = child(r, "Android", true)
            val parts = listOf("data", "obb").map { child(android, it, true) }
            val result = runCatching {
                for (base in parts) {
                    base.children.clear()
                    DataInputStream(BufferedInputStream(ParcelFileDescriptor.AutoCloseInputStream(s.list(base.file.path)))).use { input ->
                        while (input.readBoolean()) {
                            val names = input.readUTF().split('/')
                            var node = base
                            val size = input.readLong()
                            val time = input.readLong()
                            names.forEachIndexed { i, name -> node = child(node, name, i < names.lastIndex) }
                            node.size = size; node.count = 1; node.modified = time
                        }
                    }
                }
                total(r)
            }
            runOnUiThread {
                scanning = false; root = r
                expanded.addAll(parts)
                open(android)
                if (result.isFailure) toast("Deep scan incomplete: ${result.exceptionOrNull()?.message}")
                if (!isFinishing) AlertDialog.Builder(this)
                    .setTitle("Turn off Wireless debugging")
                    .setMessage("Turn it off when you've finished viewing these files. Thumbnails and opening them need Shizuku running.")
                    .setPositiveButton("OK", null).show()
            }
        }
    }
}
