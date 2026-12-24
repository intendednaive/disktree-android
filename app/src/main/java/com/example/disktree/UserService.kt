package com.example.disktree

import android.os.ParcelFileDescriptor
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.system.exitProcess

class UserService : IFiles.Stub() {
    override fun list(path: String): ParcelFileDescriptor {
        val (read, write) = ParcelFileDescriptor.createPipe()
        thread {
            runCatching {
                DataOutputStream(BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(write))).use { out ->
                    val base = File(path)
                    base.walkTopDown()
                        .onEnter { !Files.isSymbolicLink(it.toPath()) }
                        .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
                        .forEach {
                            out.writeBoolean(true)
                            out.writeUTF(it.relativeTo(base).path)
                            out.writeLong(it.length())
                            out.writeLong(it.lastModified())
                        }
                    out.writeBoolean(false)
                }
            }
        }
        return read
    }

    override fun open(path: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun delete(path: String) = File(path).deleteRecursively()

    override fun destroy() { exitProcess(0) }
}
