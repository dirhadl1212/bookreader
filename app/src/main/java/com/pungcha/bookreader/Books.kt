package com.pungcha.bookreader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class Book(val id: String, var name: String, val created: Long)

/** 책장: 책을 여러 권 나눠서 보관한다. 페이지는 각자 어느 책인지(book)를 가지고 있다. */
object Books {
    const val DEFAULT = "default"
    private const val FILE = "books.json"

    fun load(ctx: Context): MutableList<Book> {
        val f = File(ctx.filesDir, FILE)
        val out = mutableListOf<Book>()
        if (f.exists()) try {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Book(o.getString("id"), o.optString("name"), o.optLong("created")))
            }
        } catch (_: Exception) {}
        if (out.none { it.id == DEFAULT } && (out.isEmpty() || PageStore.load(ctx).any { it.book == DEFAULT })) {
            out.add(0, Book(DEFAULT, "첫 번째 책", 0))
            save(ctx, out)
        }
        return out
    }

    fun save(ctx: Context, books: List<Book>) {
        val arr = JSONArray()
        books.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("created", it.created)) }
        File(ctx.filesDir, FILE).writeText(arr.toString())
    }

    fun current(ctx: Context): String {
        val id = Voices.prefs(ctx).getString("book", DEFAULT) ?: DEFAULT
        val books = load(ctx)
        return if (books.any { it.id == id }) id else books.first().id
    }

    fun setCurrent(ctx: Context, id: String) { Voices.prefs(ctx).edit().putString("book", id).apply() }

    fun add(ctx: Context, name: String): Book {
        val books = load(ctx)
        val b = Book(UUID.randomUUID().toString().take(8), name, System.currentTimeMillis())
        books.add(b); save(ctx, books); setCurrent(ctx, b.id)
        return b
    }

    fun rename(ctx: Context, id: String, name: String) {
        val books = load(ctx)
        books.firstOrNull { it.id == id }?.name = name
        save(ctx, books)
    }

    /** 책과 그 책의 페이지를 모두 지운다 */
    fun delete(ctx: Context, id: String) {
        val all = PageStore.load(ctx)
        all.filter { it.book == id }.forEach { PageStore.deleteThumb(it) }
        PageStore.save(ctx, all.filter { it.book != id })
        val books = load(ctx).filter { it.id != id }.toMutableList()
        if (books.isEmpty()) books.add(Book(DEFAULT, "첫 번째 책", 0))
        save(ctx, books)
        setCurrent(ctx, books.first().id)
    }
}
