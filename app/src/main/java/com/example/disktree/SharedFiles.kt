package com.example.disktree

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

class SharedFiles : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri) = mimeOf(File(uri.path!!))
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val f = File(uri.path!!).canonicalFile
        val base = Environment.getExternalStorageDirectory().path
        val isAppData = f.path.startsWith("$base/Android/data/") || f.path.startsWith("$base/Android/obb/")
        return if (isAppData) MainActivity.service?.open(f.path)
        else ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) =
        MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(File(uri.path!!).name)) }
    override fun insert(uri: Uri, v: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
