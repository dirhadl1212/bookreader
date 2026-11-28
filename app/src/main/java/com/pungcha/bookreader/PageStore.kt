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
    /** 사진을 찍은 시각 (책을 앞에서부터 찍으므로 순서를 정하는 데 씀) */
    val taken: Long = added,
    /** 정해진 순서 (Claude 정리나 손으로 옮긴 결과). -1 = 아직 없음 */
    var seq: Int = -1,
    /** 어느 책의 페이지인지 */
    var book: String = Books.DEFAULT,
    /** Claude가 원본 사진과 대조해 확인했는지 */
    var verified: Boolean = false,
    /** 대조용 원본 사진 (중간 크기) */
    val photo: String = "",
) {
    fun pageNumber(): Int? = Regex("\\d+").find(page)?.value?.toIntOrNull()
}

/** 페이지 목록을 휴대폰 안(앱 전용 폴더)에 저장한다. 앱을 지우기 전까지 남아 있다. */
object PageStore {
    private const val FILE = "pages.json"

    @Synchronized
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
                        taken = o.optLong("taken", o.optLong("added")),
                        seq = o.optInt("seq", -1),
                        book = o.optString("book", Books.DEFAULT).ifEmpty { Books.DEFAULT },
                        verified = o.optBoolean("verified", false),
                        photo = o.optString("photo"),
                    )
                )
            }
            sort(out)
            out
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    fun save(ctx: Context, pages: List<Page>) {
        val arr = JSONArray()
        pages.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id).put("title", it.title).put("page", it.page)
                    .put("text", it.text).put("image", it.image).put("added", it.added).put("taken", it.taken).put("seq", it.seq).put("book", it.book).put("verified", it.verified).put("photo", it.photo)
            )
        }
        val tmp = File(ctx.filesDir, "$FILE.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(File(ctx.filesDir, FILE))
    }

    /**
     * 순서 정하기
     * 1) 먼저 사진 찍은 시각 순서로 늘어놓고
     * 2) 쪽 번호가 보인 페이지는 그 번호를 쓰고,
     *    번호가 안 보인 페이지는 '바로 앞에 찍은 번호 있는 페이지' 바로 뒤로 붙인다.
     * → 쪽 번호가 몇 장만 보여도, 섞어서 찍어도 책 순서대로 정리된다.
     */
    fun sort(pages: MutableList<Page>) {
        val byTime = pages.sortedWith(compareBy<Page>({ it.taken }, { it.added }))
        val est = HashMap<String, Double>()
        // 앞쪽(아직 번호를 못 만난 구간)은 뒤에 나오는 첫 번호보다 앞에 오게
        val firstNum = byTime.firstNotNullOfOrNull { it.pageNumber() }?.toDouble() ?: 0.0
        var base = firstNum - 1.0
        var step = 0
        val lead = byTime.indexOfFirst { it.pageNumber() != null }.let { if (it < 0) byTime.size else it }
        byTime.forEachIndexed { i, p ->
            val n = p.pageNumber()
            if (n != null) {
                base = n.toDouble(); step = 0
                est[p.id] = base
            } else if (i < lead) {
                est[p.id] = firstNum - 1.0 + (i + 1).toDouble() / (lead + 1)
            } else {
                step++
                est[p.id] = base + step * 0.001
            }
        }
        pages.sortWith(compareBy<Page>({ est[it.id] ?: 0.0 }, { it.taken }, { it.added }))
        // 순서가 정해진 페이지가 있으면 그 순서를 따르고, 새로 들어온 페이지는 뒤에 둔다
        if (pages.any { it.seq >= 0 }) {
            val pos = pages.mapIndexed { i, p -> p.id to i }.toMap()
            pages.sortWith(compareBy<Page> { if (it.seq >= 0) it.seq else 100_000 + (pos[it.id] ?: 0) })
        }
    }

    /** 지금 보이는 순서를 '정해진 순서'로 고정 */
    fun fixOrder(pages: List<Page>) { pages.forEachIndexed { i, p -> p.seq = i } }

    /** 한 권의 페이지만 바꿔 저장 (다른 책 페이지는 그대로 둔다) */
    @Synchronized
    fun saveBook(ctx: Context, book: String, pages: List<Page>) {
        val others = load(ctx).filter { it.book != book }
        save(ctx, others + pages)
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
        try { if (page.photo.isNotEmpty()) File(page.photo).delete() } catch (_: Exception) {}
    }

    /** 나중에 다시 대조할 수 있게 원본 사진을 중간 크기로 보관 */
    fun savePhoto(ctx: Context, id: String, bmp: Bitmap): String {
        val dir = File(ctx.filesDir, "photos").apply { mkdirs() }
        val s = minOf(1f, 1600f / maxOf(bmp.width, bmp.height))
        val b = if (s < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * s).toInt(), (bmp.height * s).toInt(), true) else bmp
        val f = File(dir, "$id.jpg")
        FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        return f.absolutePath
    }

    /** 같은 페이지를 두 번 찍었는지 확인할 때 쓰는 열쇠 */
    fun key(text: String): String = text.replace(Regex("\\s"), "").take(60)
}
