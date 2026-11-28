package com.pungcha.bookreader

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** 찍은 페이지 하나. text는 사진에 쓰여 있던 글 그대로(필요하면 직접 고칠 수 있음). */
data class Page(
    val id: String,
    var title: String,
    var page: String,
    var text: String,
    val image: String,
    val added: Long,
) {
    fun pageNumber(): Int? = Regex("\\d+").find(page)?.value?.toIntOrNull()
}

/** 페이지 목록을 휴대폰 안(앱 전용 폴더)에 저장한다. 앱을 지우기 전까지 남아 있다. */
object PageStore {
    private const val FILE = "pages.json"

    fun load(ctx: Context): MutableList<Page> {
        val f = File(ctx.filesDir, FILE)
        if (!f.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(f.readText())
            val out = mutableListOf<Page>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    Page(
                        id = o.getString("id"),
                        title = o.optString("title"),
                        page = o.optString("page"),
                        text = o.optString("text"),
                        image = o.optString("image"),
                        added = o.optLong("added"),
                    )
                )
            }
            sort(out)
            out
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    fun save(ctx: Context, pages: List<Page>) {
        val arr = JSONArray()
        pages.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id).put("title", it.title).put("page", it.page)
                    .put("text", it.text).put("image", it.image).put("added", it.added)
            )
        }
        val tmp = File(ctx.filesDir, "$FILE.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(File(ctx.filesDir, FILE))
    }

    /** 쪽 번호가 있으면 쪽 번호 순서, 없으면 찍은 순서 */
    fun sort(pages: MutableList<Page>) {
        pages.sortWith(compareBy<Page>({ it.pageNumber() ?: Int.MAX_VALUE }, { it.added }))
    }

    fun saveThumb(ctx: Context, id: String, bmp: Bitmap): String {
        val dir = File(ctx.filesDir, "thumbs").apply { mkdirs() }
        val scale = 320f / maxOf(bmp.width, bmp.height)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(
            bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true
        ) else bmp
        val f = File(dir, "$id.jpg")
        FileOutputStream(f).use { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        return f.absolutePath
    }

    fun deleteThumb(page: Page) {
        try { File(page.image).delete() } catch (_: Exception) {}
    }

    /** 같은 페이지를 두 번 찍었는지 확인할 때 쓰는 열쇠 */
    fun key(text: String): String = text.replace(Regex("\\s"), "").take(60)
}
