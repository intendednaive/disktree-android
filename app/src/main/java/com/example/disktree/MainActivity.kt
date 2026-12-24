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
import java.io.File
import java.nio.file.Files
import kotlin.concurrent.thread

class Node(val file: File, val parent: Node?, var isDir: Boolean = file.isDirectory) {
    var size = 0L
    var count = 0
    val children = mutableListOf<Node>()
}

class MainActivity : Activity() {
    private var root: Node? = null
    private var current: Node? = null
    private var largest = false
    private var scanning = false
    private var rows = listOf<Node>()
    private lateinit var title: TextView
    private lateinit var list: ListView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        title = TextView(this).apply { textSize = 15f; setPadding(32, 24, 32, 24) }
        list = ListView(this)
        val bar = LinearLayout(this)
        fun button(text: String, action: () -> Unit) = bar.addView(
            Button(this).apply { this.text = text; setOnClickListener { action() } },
            LinearLayout.LayoutParams(0, -2, 1f))
        button("Rescan") { scan() }
        button("Folders") { largest = false; show() }
        button("Largest") { largest = true; show() }
        button("Apps") { showApps() }
        button("Deep") { deepScan() }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(title); addView(bar); addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        list.setOnItemClickListener { _, _, i, _ ->
            val n = rows[i]
            if (n.isDir) { current = n; show() } else toast(n.file.absolutePath)
        }
        list.setOnItemLongClickListener { _, _, i, _ -> confirmDelete(rows[i]); true }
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

    private fun scan() {
        if (!hasAccess()) return askAccess(true)
        if (scanning) return
        scanning = true
        root = null; current = null; rows = emptyList(); list.adapter = null
        title.text = "Scanning… this can take a few minutes"
        thread {
            val r = Node(Environment.getExternalStorageDirectory(), null)
            walk(r)
            runOnUiThread { scanning = false; root = r; current = r; show() }
        }
    }

    private fun walk(n: Node) {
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

    private fun files(n: Node): Sequence<Node> =
        if (n.isDir) n.children.asSequence().flatMap { files(it) } else sequenceOf(n)

    private fun fmt(s: Long) = Formatter.formatFileSize(this, s)

    private fun show() {
        val c = current ?: return
        rows = if (largest) files(root!!).sortedByDescending { it.size }.take(200).toList()
               else c.children.sortedByDescending { it.size }
        val total = if (largest) root!!.size else c.size
        val disk = StatFs(root!!.file.path)
        title.text = (if (largest) "200 largest files" else c.file.path) +
            "\n${fmt(total)} · Free ${fmt(disk.availableBytes)} of ${fmt(disk.totalBytes)}"
        list.adapter = object : BaseAdapter() {
            override fun getCount() = rows.size
            override fun getItem(i: Int) = rows[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, p: ViewGroup): View {
                val n = rows[i]
                val pct = if (total > 0) (n.size * 100 / total).toInt() else 0
                return LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(32, 20, 32, 20)
                    addView(TextView(context).apply {
                        textSize = 16f
                        text = (if (n.isDir) "📁 " else "📄 ") + n.file.name
                    })
                    addView(TextView(context).apply {
                        text = "${fmt(n.size)} · $pct%" +
                            if (n.isDir) " · ${n.count} files"
                            else if (largest) "\n${n.file.parent}" else ""
                    })
                    addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
                        .apply { progress = pct })
                }
            }
        }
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
                    show()
                } else { toast("Couldn't delete everything, rescanning"); scan() }
            }.show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val p = current?.parent
        if (largest) { largest = false; show() }
        else if (p != null) { current = p; show() }
        else super.onBackPressed()
    }

    private var service: IFiles? = null
    private fun isPrivate(f: File) = listOf("data", "obb").any {
        val base = "${Environment.getExternalStorageDirectory()}/Android/$it"
        f.path == base || f.path.startsWith("$base/")
    }

    private fun remove(f: File) =
        if (isPrivate(f)) runCatching { service!!.delete(f.path) }.getOrDefault(false)
        else f.deleteRecursively()

    private fun showApps() {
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
            val apps = packageManager.getInstalledApplications(0).mapNotNull { a ->
                runCatching {
                    val q = stats.queryStatsForPackage(StorageManager.UUID_DEFAULT, a.packageName, android.os.Process.myUserHandle())
                    Triple(a.loadLabel(packageManager).toString(), a.packageName, q)
                }.getOrNull()
            }.sortedByDescending { it.third.appBytes + it.third.dataBytes }
            val text = apps.map { (name, _, q) ->
                "$name\n${fmt(q.appBytes + q.dataBytes)} (app ${fmt(q.appBytes)}, data ${fmt(q.dataBytes)}, of which cache ${fmt(q.cacheBytes)})"
            }.toTypedArray()
            runOnUiThread {
                if (!isFinishing) AlertDialog.Builder(this).setTitle("Apps (tap to manage)")
                    .setItems(text) { _, i -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${apps[i].second}"))) }
                    .setPositiveButton("Close", null).show()
            }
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
            .daemon(false).processNameSuffix("files").version(1), connection)
    }

    private fun child(p: Node, name: String, dir: Boolean) =
        p.children.find { it.file.name == name }
            ?: Node(File(p.file, name), p, dir).also { p.children.add(it) }

    private fun total(n: Node) {
        if (!n.isDir) return
        n.children.forEach { total(it) }
        n.size = n.children.sumOf { it.size }
        n.count = n.children.sumOf { it.count }
    }

    private fun readPrivate() {
        val s = service ?: return
        val r = root ?: return
        if (scanning) return
        scanning = true
        root = null; current = null; rows = emptyList(); list.adapter = null
        title.text = "Deep scanning Android/data and Android/obb…"
        thread {
            val result = runCatching {
                for (part in listOf("data", "obb")) {
                    val base = child(child(r, "Android", true), part, true)
                    base.children.clear()
                    DataInputStream(BufferedInputStream(ParcelFileDescriptor.AutoCloseInputStream(s.list(base.file.path)))).use { input ->
                        while (input.readBoolean()) {
                            val names = input.readUTF().split('/')
                            val size = input.readLong()
                            var node = base
                            names.forEachIndexed { i, name -> node = child(node, name, i < names.lastIndex) }
                            node.size = size; node.count = 1
                        }
                    }
                }
                total(r)
            }
            runOnUiThread {
                scanning = false; root = r; current = r; show()
                if (result.isFailure) toast("Deep scan incomplete: ${result.exceptionOrNull()?.message}")
                if (!isFinishing) AlertDialog.Builder(this)
                    .setTitle("Turn off Wireless debugging")
                    .setMessage("The deep scan has ended. Turn off Wireless debugging, especially on networks you don't trust.")
                    .setNegativeButton("Later", null)
                    .setPositiveButton("Open settings") { _, _ ->
                        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                    }.show()
            }
        }
    }
}
