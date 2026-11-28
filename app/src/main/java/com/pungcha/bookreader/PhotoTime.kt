package com.pungcha.bookreader

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import java.text.SimpleDateFormat
import java.util.Locale

/** 사진을 찍은 시각을 알아낸다: 갤러리 정보 → 사진 속 촬영 정보(EXIF) → 파일 이름(20261128_081346) 순서 */
object PhotoTime {
    fun of(ctx: Context, uri: Uri): Long {
        fromMediaStore(ctx, uri)?.let { return it }
        fromExif(ctx, uri)?.let { return it }
        fromName(ctx, uri)?.let { return it }
        return System.currentTimeMillis()
    }

    private fun fromMediaStore(ctx: Context, uri: Uri): Long? = try {
        ctx.contentResolver.query(uri, arrayOf(MediaStore.Images.Media.DATE_TAKEN), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it > 0 } else null
        }
    } catch (_: Exception) { null }

    private fun fromExif(ctx: Context, uri: Uri): Long? = try {
        ctx.contentResolver.openInputStream(uri)?.use { s ->
            val e = ExifInterface(s)
            val t = e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: e.getAttribute(ExifInterface.TAG_DATETIME)
            t?.let { SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(it)?.time }
        }
    } catch (_: Exception) { null }

    private fun fromName(ctx: Context, uri: Uri): Long? = try {
        val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment
        val m = name?.let { Regex("(20\\d{6})[_-]?(\\d{6})").find(it) }
        m?.let { SimpleDateFormat("yyyyMMddHHmmss", Locale.US).parse(it.groupValues[1] + it.groupValues[2])?.time }
    } catch (_: Exception) { null }
}
