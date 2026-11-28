package com.pungcha.bookreader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** 진행 상황을 화면에 알려 주는 통로 (화면이 열려 있을 때만 받음) */
object Jobs {
    private val main = Handler(Looper.getMainLooper())
    @Volatile var status: String = ""
    @Volatile var running = false
    /** 다 끝나면 화면이 바로 열어 읽어 줄 페이지 (공유로 들어온 사진) */
    @Volatile var openKey: String? = null
    @Volatile var openBook: String? = null
    var onChange: (() -> Unit)? = null

    fun post(msg: String) {
        status = msg
        main.post { onChange?.invoke() }
    }
}

/**
 * 사진 글자 읽기 → Claude 사진 대조 → 저장 → 이야기 순서 정리를
 * 알림창에 진행 상황을 띄운 채 백그라운드에서 끝까지 한다.
 * (다른 앱을 쓰거나 화면을 꺼도 계속된다)
 */
class WorkService : Service() {

    companion object {
        private const val CH = "work"
        private const val NOTI = 7
        private const val A_IMPORT = "import"
        private const val A_REVERIFY = "reverify"

        /** 사진 파일(앱 폴더에 복사해 둔 것)을 넣어 처리 */
        fun import(c: Context, files: List<String>, taken: List<Long>, book: String, openAfter: Boolean) {
            val i = Intent(c, WorkService::class.java).setAction(A_IMPORT)
                .putExtra("files", files.toTypedArray())
                .putExtra("taken", taken.toLongArray())
                .putExtra("book", book)
                .putExtra("open", openAfter)
            ContextCompat.startForegroundService(c, i)
        }

        /** 확인 전 페이지를 원본 사진과 다시 대조 */
        fun reverify(c: Context, ids: List<String>, book: String) {
            val i = Intent(c, WorkService::class.java).setAction(A_REVERIFY)
                .putExtra("ids", ids.toTypedArray())
                .putExtra("book", book)
            ContextCompat.startForegroundService(c, i)
        }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val pending = AtomicInteger(0)
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "사진 읽기·대조", NotificationManager.IMPORTANCE_LOW))
        wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bookreader:work").apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(this, NOTI, notification("준비 중…", 0, 0),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (intent == null) { maybeStop(); return START_NOT_STICKY }
        pending.incrementAndGet()
        Jobs.running = true
        wake?.acquire(60 * 60 * 1000L)
        worker.execute {
            try {
                when (intent.action) {
                    A_IMPORT -> doImport(
                        intent.getStringArrayExtra("files")?.toList().orEmpty(),
                        intent.getLongArrayExtra("taken")?.toList().orEmpty(),
                        intent.getStringExtra("book") ?: Books.DEFAULT,
                        intent.getBooleanExtra("open", false),
                    )
                    A_REVERIFY -> doReverify(
                        intent.getStringArrayExtra("ids")?.toList().orEmpty(),
                        intent.getStringExtra("book") ?: Books.DEFAULT,
                    )
                }
            } catch (e: Exception) {
                Jobs.post("작업 중 문제가 생겼어요: ${e.message}")
            } finally {
                if (pending.decrementAndGet() == 0) maybeStop()
            }
        }
        return START_NOT_STICKY
    }

    private fun maybeStop() {
        if (pending.get() > 0) return
        Jobs.running = false
        Jobs.post(Jobs.status) // 화면이 열려 있으면 마무리(공유 사진 바로 읽기 등)
        try { wake?.release() } catch (_: Exception) {}
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        try { wake?.release() } catch (_: Exception) {}
        worker.shutdown()
        super.onDestroy()
    }

    private fun notification(text: String, done: Int, total: Int): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(open)
            .apply { if (total > 0) setProgress(total, done, false) }
            .build()
    }

    private fun progress(text: String, done: Int, total: Int) {
        Jobs.post(text)
        getSystemService(NotificationManager::class.java).notify(NOTI, notification(text, done, total))
    }

    private fun apiKey(): String =
        Voices.prefs(this).getString("apiKey", "")?.trim().orEmpty()

    private fun bookPages(book: String): MutableList<Page> =
        PageStore.load(this).filter { it.book == book }.toMutableList().also { PageStore.sort(it) }

    // ---------------- 사진 넣기 ----------------

    private fun doImport(files: List<String>, taken: List<Long>, book: String, openAfter: Boolean) {
        var added = 0; var dup = 0; var fail = 0; var unverified = 0
        var verifyError: String? = null
        var firstKey: String? = null
        val key = apiKey()
        files.forEachIndexed { n, path ->
            val f = File(path)
            try {
                progress("글자 읽는 중… ${n + 1} / ${files.size}장", n, files.size)
                val r = Ocr.read(this, Uri.fromFile(f))
                var text = r.text
                var pageNo = r.page
                var verified = false
                if (key.isNotEmpty()) {
                    progress("사진과 글자 대조하는 중… ${n + 1} / ${files.size}장", n, files.size)
                    try {
                        val v = Verifier.verify(key, r.bitmap, r.text)
                        text = v.text
                        if (v.page.isNotEmpty()) pageNo = v.page
                        verified = true
                    } catch (e: Exception) { unverified++; verifyError = e.message }
                }
                if (text.count { it in '가'..'힣' } < 5) { fail++; return@forEachIndexed }
                val k = PageStore.key(text)
                if (firstKey == null) firstKey = k
                synchronized(PageStore) {
                    val pages = bookPages(book)
                    if (pages.any { PageStore.key(it.text) == k }) { dup++; return@synchronized }
                    val id = UUID.randomUUID().toString().take(12)
                    pages.add(Page(
                        id = id,
                        title = makeTitle(text),
                        page = pageNo,
                        text = text,
                        image = PageStore.saveThumb(this, id, r.bitmap),
                        added = System.currentTimeMillis() + n,
                        taken = taken.getOrNull(n) ?: System.currentTimeMillis(),
                        book = book,
                        verified = verified,
                        photo = PageStore.savePhoto(this, id, r.bitmap),
                    ))
                    PageStore.sort(pages)
                    PageStore.saveBook(this, book, pages)
                    added++
                }
            } catch (e: Exception) {
                fail++
            } finally {
                f.delete()
            }
            Jobs.post(Jobs.status) // 목록 새로고침
        }
        // 새 페이지가 들어왔으면 이야기 순서로 정리
        if (added > 0 && key.isNotEmpty()) orderBook(book, key, files.size)
        val msg = buildString {
            append("${added}장을 넣었어요.")
            if (dup > 0) append(" 이미 있는 페이지 ${dup}장은 뺐어요.")
            if (fail > 0) append(" ${fail}장은 글자를 찾지 못했어요. 밝은 곳에서 다시 찍어 주세요.")
            if (key.isEmpty() && added > 0) append(" (🔀 버튼에 API 키를 넣으면 사진과 대조해 오타를 고쳐요)")
            else if (unverified > 0) append(" ${unverified}장은 사진 대조를 못 했어요: $verifyError ('확인 전 다시 대조하기'를 눌러 주세요)")
        }
        if (openAfter && firstKey != null) { Jobs.openKey = firstKey; Jobs.openBook = book }
        Jobs.post(msg)
        notifyDone(msg)
    }

    // ---------------- 다시 대조 ----------------

    private fun doReverify(ids: List<String>, book: String) {
        val key = apiKey()
        if (key.isEmpty()) { Jobs.post("API 키를 먼저 넣어 주세요."); return }
        var ok = 0
        var err: String? = null
        for ((n, id) in ids.withIndex()) {
            progress("사진과 글자 대조하는 중… ${n + 1} / ${ids.size}쪽", n, ids.size)
            val p = bookPages(book).firstOrNull { it.id == id } ?: continue
            if (p.photo.isEmpty() || !File(p.photo).exists()) continue
            try {
                val v = Verifier.verify(key, BitmapFactory.decodeFile(p.photo), p.text)
                synchronized(PageStore) {
                    val pages = bookPages(book)
                    pages.firstOrNull { it.id == id }?.let {
                        it.text = v.text
                        if (v.page.isNotEmpty()) it.page = v.page
                        it.verified = true
                    }
                    PageStore.sort(pages)
                    PageStore.saveBook(this, book, pages)
                }
                ok++
                Jobs.post(Jobs.status)
            } catch (e: Exception) {
                err = e.message
                // 키·잔액·인터넷 문제면 더 해도 같으니 멈춘다
                if (e is Verifier.VerifyError && (err?.contains("키") == true || err?.contains("크레딧") == true || err?.contains("인터넷") == true)) break
            }
        }
        if (ok > 0) orderBook(book, key, ids.size)
        val left = ids.size - ok
        val msg = if (left == 0) "${ok}쪽 모두 사진과 대조했어요."
            else "${ok}쪽 대조했어요. ${left}쪽은 못 했어요: $err (다시 누르면 남은 것만 이어서 해요)"
        Jobs.post(msg)
        notifyDone(msg)
    }

    // ---------------- 순서 정리 ----------------

    private fun orderBook(book: String, key: String, total: Int) {
        progress("🔀 이야기 순서로 정리하는 중…", total, total)
        try {
            val snapshot = bookPages(book)
            if (snapshot.size < 2) return
            val ids = Orderer.order(key, snapshot)
            synchronized(PageStore) {
                val pages = bookPages(book)
                val idx = ids.withIndex().associate { it.value to it.index }
                pages.forEachIndexed { i, p -> p.seq = idx[p.id] ?: (ids.size + i) }
                PageStore.sort(pages)
                PageStore.saveBook(this, book, pages)
            }
        } catch (_: Exception) {
            // 순서 정리는 실패해도 페이지는 그대로 둔다 (첫 화면 🔀 버튼으로 다시 할 수 있음)
        }
    }

    private fun notifyDone(msg: String) {
        val nm = getSystemService(NotificationManager::class.java)
        val open = PendingIntent.getActivity(this, 1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        nm.notify(NOTI + 1, NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_agenda)
            .setContentTitle("다 됐어요 📚")
            .setContentText(msg)
            .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build())
    }

    private fun makeTitle(text: String): String {
        val first = text.split(Regex("(?<=[.!?])\\s")).firstOrNull() ?: text
        val clean = first.replace(Regex("[“”\"]"), "").trim()
        return if (clean.length > 20) clean.take(20) + "…" else clean
    }
}
