package com.lsmesh.uwbstaging

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException

/** Read-only access for the same-signature Fusion viewer. */
class LocalRangesProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        val name = when (uri.path) {
            "/latest" -> "demo-distances.json"
            "/dual" -> "dual-distances.json"
            "/wifi" -> "wifi-peer-ranges.json"
            else -> throw FileNotFoundException()
        }
        val file = AtomicFile(File(requireNotNull(context).filesDir, name))
        val descriptor = file.openRead().use { ParcelFileDescriptor.dup(it.fd) }
        return descriptor
    }

    override fun getType(uri: Uri) = "application/json"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?,
                        selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
