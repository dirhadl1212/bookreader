package com.pungcha.bookreader

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private val pages = mutableListOf<Page>()
    private lateinit var adapter: PageAdapter
    private lateinit var status: TextView
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private val worker = Executors.newSingleThreadExecutor()
    private var cameraUri: Uri? = null
    private var busy = false
    private var book = Books.DEFAULT
    private var tts: android.speech.tts.TextToSpeech? = null

    private val takePicture =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
            val uri = cameraUri
            if (ok && uri != null) process(listOf(uri), fromCamera = true, openAfter = false)
        }

    // 장수 제한 없이 여러 장 고르기 (갤러리·파일 앱 모두)
    private val pickImages =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
            if (uris.isNotEmpty()) process(uris, fromCamera = false, openAfter = false)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        cameraUri = savedInstanceState?.getString("cameraUri")?.let(Uri::parse)

        status = findViewById(R.id.status)
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        adapter = PageAdapter()
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> openReader(pos, autoplay = false) }
        list.setOnItemLongClickListener { _, _, pos, _ -> showOptions(pos); true }

        findViewById<MaterialButton>(R.id.btnCamera).setOnClickListener { openCamera() }
        findViewById<MaterialButton>(R.id.btnBook).setOnClickListener { if (!busy) openBooks() }
        findViewById<MaterialButton>(R.id.btnVoice).setOnClickListener { openVoice() }
        findViewById<MaterialButton>(R.id.btnRetry).setOnClickListener { retryAll() }
        findViewById<MaterialButton>(R.id.btnOrder).apply {
            setOnClickListener { if (apiKey().isEmpty()) askKey { runOrder(null) } else runOrder(null) }
            setOnLongClickListener { askKey(null); true }
        }
        findViewById<MaterialButton>(R.id.btnGallery).setOnClickListener {
            pickImages.launch("image/*")
        }

        status.text = "버전 ${Updater.currentName(this)} · " + status.text
        Updater.checkOnStart(this)

        // 갤러리에서 공유하거나 '다른 앱으로 열기'로 들어온 사진 (화면 회전 때 두 번 처리하지 않도록)
        if (savedInstanceState == null) handleShared(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShared(intent)
    }

    private fun handleShared(i: Intent?) {
        if (i == null) return
        val uris = mutableListOf<Uri>()
        when (i.action) {
            Intent.ACTION_SEND -> streamUri(i)?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> uris.addAll(streamUris(i))
            Intent.ACTION_VIEW -> i.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        reload()
        process(uris, fromCamera = false, openAfter = true)
    }

    @Suppress("DEPRECATION")
    private fun streamUri(i: Intent): Uri? =
        if (android.os.Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else i.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun streamUris(i: Intent): List<Uri> =
        (if (android.os.Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)) ?: emptyList()

    override fun onResume() {
        super.onResume()
        if (!busy) reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        cameraUri?.let { outState.putString("cameraUri", it.toString()) }
    }

    private fun reload() {
        book = Books.current(this)
        pages.clear()
        pages.addAll(PageStore.load(this).filter { it.book == book })
        PageStore.sort(pages)
        val name = Books.load(this).firstOrNull { it.id == book }?.name ?: "책"
        findViewById<MaterialButton>(R.id.btnBook).text = "📚 $name ▾"
        refresh()
    }

    override fun onDestroy() {
        tts?.shutdown()
        super.onDestroy()
    }

    /** 🔊 목소리·속도: 휴대폰 음성 엔진을 켠 뒤 설정 창을 연다 */
    private fun openVoice() {
        val t = tts
        val reopen: (Boolean) -> Unit = { changed -> if (changed) { tts?.shutdown(); tts = null; openVoice() } }
        if (t != null) { Voices.showDialog(this, t, reopen); return }
        status.text = "목소리를 불러오는 중…"
        tts = Voices.create(this) { s ->
            val engine = tts
            if (engine != null && s == android.speech.tts.TextToSpeech.SUCCESS) {
                engine.setLanguage(java.util.Locale.KOREAN)
                status.text = ""
                Voices.showDialog(this, engine, reopen)
            } else {
                status.text = "휴대폰 음성 엔진을 찾지 못했어요."
                tts = null
            }
        }
    }

    /** 📚 책 고르기 / 새 책 / 이름 바꾸기 / 지우기 */
    private fun openBooks() {
        val books = Books.load(this)
        val counts = PageStore.load(this).groupingBy { it.book }.eachCount()
        val names = books.map { "${if (it.id == book) "✔ " else ""}${it.name}  (${counts[it.id] ?: 0}쪽)" } +
            listOf("＋ 새 책 만들기", "✏️ 지금 책 이름 바꾸기", "🗑 지금 책 지우기")
        AlertDialog.Builder(this)
            .setTitle("📚 책장")
            .setItems(names.toTypedArray()) { _, i ->
                when {
                    i < books.size -> { Books.setCurrent(this, books[i].id); reload() }
                    i == books.size -> nameDialog("새 책 이름", "") { n -> Books.add(this, n); reload() }
                    i == books.size + 1 -> {
                        val cur = books.firstOrNull { it.id == book }
                        nameDialog("책 이름 바꾸기", cur?.name ?: "") { n -> Books.rename(this, book, n); reload() }
                    }
                    else -> {
                        val cur = books.firstOrNull { it.id == book } ?: return@setItems
                        AlertDialog.Builder(this)
                            .setMessage("‘${cur.name}’ 책과 그 안의 페이지 ${counts[cur.id] ?: 0}쪽을 모두 지울까요?")
                            .setPositiveButton("지우기") { _, _ -> Books.delete(this, cur.id); reload() }
                            .setNegativeButton("취소", null).show()
                    }
                }
            }
            .show()
    }

    private fun nameDialog(title: String, value: String, done: (String) -> Unit) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply { setText(value); hint = "예: 라만차의 기사 돈키호테"; setSingleLine() }
        val box = LinearLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input, LinearLayout.LayoutParams(-1, -2)) }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("확인") { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(done) }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun refresh() {
        adapter.notifyDataSetChanged()
        // 대조 못 한 페이지(원본 사진이 있는 것)가 있으면 '다시 대조' 버튼을 보여 준다
        val waiting = pages.count { !it.verified && it.photo.isNotEmpty() && File(it.photo).exists() }
        findViewById<MaterialButton>(R.id.btnRetry).apply {
            visibility = if (waiting > 0) View.VISIBLE else View.GONE
            text = "🔍 확인 전 ${waiting}쪽 다시 대조하기"
        }
        val none = pages.isEmpty()
        empty.visibility = if (none) View.VISIBLE else View.GONE
        list.visibility = if (none) View.GONE else View.VISIBLE
    }

    private fun openCamera() {
        if (busy) return
        val dir = File(cacheDir, "camera").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val f = File(dir, "shot_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        cameraUri = uri
        takePicture.launch(uri)
    }

    private fun openReader(pos: Int, autoplay: Boolean) {
        startActivity(
            Intent(this, ReaderActivity::class.java)
                .putExtra("index", pos)
                .putExtra("autoplay", autoplay)
        )
    }

    /** 사진에서 글자를 읽어 페이지로 저장 (휴대폰 안에서 처리) */
    private fun process(uris: List<Uri>, fromCamera: Boolean, openAfter: Boolean) {
        if (busy) return
        busy = true
        status.text = "글자 읽는 중… 0 / ${uris.size}장"
        worker.execute {
            // 찍은 시각 순서대로 처리 (책 앞쪽부터)
            val ordered = uris.map { it to PhotoTime.of(this, it) }.sortedBy { it.second }
            var added = 0
            var dup = 0
            var fail = 0
            var firstKey: String? = null
            var unverified = 0
            var verifyError: String? = null
            ordered.forEachIndexed { n, (uri, taken) ->
                runOnUiThread { status.text = "글자 읽는 중… ${n + 1} / ${uris.size}장" }
                try {
                    val r = Ocr.read(this, uri)
                    // 휴대폰이 읽은 글을 Claude가 원본 사진과 대조해 바로잡는다 (키가 있을 때)
                    var text = r.text
                    var pageNo = r.page
                    var verified = false
                    val key = apiKey()
                    if (key.isNotEmpty()) {
                        runOnUiThread { status.text = "사진과 글자 대조하는 중… ${n + 1} / ${uris.size}장" }
                        try {
                            val v = Verifier.verify(key, r.bitmap, r.text)
                            text = v.text
                            if (v.page.isNotEmpty()) pageNo = v.page
                            verified = true
                        } catch (e: Exception) {
                            unverified++
                            verifyError = e.message
                        }
                    }
                    if (text.count { it in '가'..'힣' } < 5) {
                        fail++
                    } else {
                        val id = UUID.randomUUID().toString().take(12)
                        val thumb = PageStore.saveThumb(this, id, r.bitmap)
                        val photo = PageStore.savePhoto(this, id, r.bitmap)
                        val page = Page(
                            id = id,
                            title = makeTitle(text),
                            page = pageNo,
                            text = text,
                            image = thumb,
                            added = System.currentTimeMillis() + n,
                            taken = taken,
                            book = book,
                            verified = verified,
                            photo = photo,
                        )
                        val latch = java.util.concurrent.CountDownLatch(1)
                        runOnUiThread {
                            val k = PageStore.key(page.text)
                            if (firstKey == null) firstKey = k
                            if (pages.any { PageStore.key(it.text) == k }) {
                                PageStore.deleteThumb(page); dup++
                            } else {
                                pages.add(page)
                                PageStore.sort(pages)
                                PageStore.saveBook(this, book, pages)
                                refresh()
                                added++
                            }
                            latch.countDown()
                        }
                        latch.await()
                    }
                } catch (e: Exception) {
                    fail++
                }
            }
            runOnUiThread {
                busy = false
                val msg = buildString {
                    append("${added}장을 읽었어요.")
                    if (dup > 0) append(" 이미 있는 페이지 ${dup}장은 뺐어요.")
                    if (fail > 0) append(" ${fail}장은 글자를 찾지 못했어요. 밝은 곳에서 다시 찍어 주세요.")
                    if (apiKey().isEmpty() && added > 0) append(" (🔀 버튼에 API 키를 넣으면 사진과 대조해 오타를 고쳐요)")
                    else if (unverified > 0) append(" ${unverified}장은 사진 대조를 못 했어요: $verifyError (길게 눌러 다시 대조할 수 있어요)")
                }
                status.text = msg
                // 공유로 들어온 사진은 바로 읽어 주기 시작 (이미 있던 페이지여도 그 페이지부터)
                val openNow = {
                    if (openAfter && firstKey != null) {
                        val idx = pages.indexOfFirst { PageStore.key(it.text) == firstKey }
                        if (idx >= 0) openReader(idx, autoplay = true)
                    }
                }
                // API 키가 있으면 새 페이지가 들어올 때마다 이야기 순서로 자동 정리
                if (added > 0 && pages.size >= 2 && apiKey().isNotEmpty()) runOrder(openNow) else openNow()
                if (fromCamera && added > 0) {
                    Snackbar.make(list, "다음 페이지도 찍을까요?", Snackbar.LENGTH_LONG)
                        .setAction("📷 찍기") { openCamera() }
                        .show()
                }
            }
        }
    }

    /** 페이지 첫 문장으로 짧은 제목을 만든다 (길게 눌러 바꿀 수 있음) */
    private fun makeTitle(text: String): String {
        val first = text.split(Regex("(?<=[.!?])\\s")).firstOrNull() ?: text
        val clean = first.replace(Regex("[“”\"]"), "").trim()
        return if (clean.length > 20) clean.take(20) + "…" else clean
    }

    private fun showOptions(pos: Int) {
        val p = pages.getOrNull(pos) ?: return
        AlertDialog.Builder(this)
            .setTitle(p.title)
            .setItems(arrayOf("⬆ 위로 옮기기", "⬇ 아래로 옮기기", "🔍 사진과 다시 대조해 오타 고치기", "✏️ 제목·쪽 번호·글자 직접 고치기", "🗑 이 페이지 지우기")) { _, which ->
                when (which) {
                    0 -> move(pos, -1)
                    1 -> move(pos, +1)
                    2 -> reverify(p)
                    3 -> editPage(p)
                    else -> confirmDelete(p)
                }
            }
            .show()
    }

    /** 확인 전 페이지를 모두 차례로 다시 대조 (중간에 멈췄어도 남은 것만 이어서) */
    private fun retryAll() {
        if (busy) return
        val key = apiKey()
        if (key.isEmpty()) { askKey { retryAll() }; return }
        val todo = pages.filter { !it.verified && it.photo.isNotEmpty() && File(it.photo).exists() }
        if (todo.isEmpty()) return
        busy = true
        worker.execute {
            var ok = 0
            var err: String? = null
            for ((i, p) in todo.withIndex()) {
                runOnUiThread { status.text = "사진과 글자 대조하는 중… ${i + 1} / ${todo.size}쪽" }
                try {
                    val v = Verifier.verify(key, BitmapFactory.decodeFile(p.photo), p.text)
                    val latch = java.util.concurrent.CountDownLatch(1)
                    runOnUiThread {
                        p.text = v.text
                        if (v.page.isNotEmpty()) p.page = v.page
                        p.verified = true
                        PageStore.saveBook(this, book, pages)
                        refresh()
                        latch.countDown()
                    }
                    latch.await()
                    ok++
                } catch (e: Exception) {
                    err = e.message
                    // 키·잔액·인터넷 문제면 더 해도 같으니 멈춘다
                    if (e is Verifier.VerifyError && (err?.contains("키") == true || err?.contains("크레딧") == true || err?.contains("인터넷") == true)) break
                }
            }
            runOnUiThread {
                busy = false
                PageStore.sort(pages)
                refresh()
                val left = todo.size - ok
                status.text = if (left == 0) "${ok}쪽 모두 사진과 대조했어요." else "${ok}쪽 대조했어요. ${left}쪽은 못 했어요: $err (버튼을 다시 누르면 남은 것만 이어서 해요)"
                if (ok > 0) runOrder(null)
            }
        }
    }

    /** 보관해 둔 원본 사진으로 다시 대조 */
    private fun reverify(p: Page) {
        if (busy) return
        val key = apiKey()
        if (key.isEmpty()) { askKey { reverify(p) }; return }
        if (p.photo.isEmpty() || !File(p.photo).exists()) {
            status.text = "이 페이지는 원본 사진이 보관되어 있지 않아요(예전 버전에서 넣은 페이지). 사진을 다시 넣어 주세요."
            return
        }
        busy = true
        status.text = "사진과 글자 대조하는 중…"
        worker.execute {
            val result = try {
                val bmp = BitmapFactory.decodeFile(p.photo)
                Result.success(Verifier.verify(key, bmp, p.text))
            } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                busy = false
                result.onSuccess { v ->
                    val changed = v.text != p.text
                    p.text = v.text
                    if (v.page.isNotEmpty()) p.page = v.page
                    p.verified = true
                    PageStore.sort(pages)
                    PageStore.saveBook(this, book, pages)
                    refresh()
                    status.text = if (changed) "사진과 대조해서 고쳤어요." else "사진과 똑같아요. 고칠 곳이 없어요."
                }.onFailure { e -> status.text = "대조하지 못했어요: ${e.message}" }
            }
        }
    }

    private fun move(pos: Int, dir: Int) {
        val to = pos + dir
        if (to < 0 || to >= pages.size) return
        PageStore.fixOrder(pages)
        val a = pages[pos]; val b = pages[to]
        val t = a.seq; a.seq = b.seq; b.seq = t
        PageStore.sort(pages)
        PageStore.saveBook(this, book, pages)
        refresh()
        list.setSelection(maxOf(0, to - 1))
    }

    private fun apiKey(): String =
        getSharedPreferences("settings", MODE_PRIVATE).getString("apiKey", "")?.trim().orEmpty()

    /** Anthropic API 키를 휴대폰 안에만 저장 (다른 곳으로 보내지 않음, Claude 요청에만 사용) */
    private fun askKey(then: (() -> Unit)?) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            hint = "sk-ant-로 시작하는 키를 붙여 넣으세요"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(apiKey())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(TextView(this@MainActivity).apply {
                text = "페이지 글을 Claude에게 보내 이야기 순서를 맞춰요. 사진은 보내지 않아요.\n키는 이 휴대폰 안에만 저장돼요. (버튼을 길게 누르면 키를 바꿀 수 있어요)"
                textSize = 14f
            })
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Anthropic API 키")
            .setView(box)
            .setPositiveButton("저장") { _, _ ->
                val k = input.text.toString().trim()
                getSharedPreferences("settings", MODE_PRIVATE).edit().putString("apiKey", k).apply()
                if (k.isNotEmpty()) then?.invoke()
            }
            .setNeutralButton("키 지우기") { _, _ ->
                getSharedPreferences("settings", MODE_PRIVATE).edit().remove("apiKey").apply()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    /** Claude에게 이야기 순서를 물어 정리. 끝나면 after 실행 */
    private fun runOrder(after: (() -> Unit)?) {
        if (busy) return
        if (pages.size < 2) { after?.invoke(); return }
        val key = apiKey()
        if (key.isEmpty()) { after?.invoke(); return }
        busy = true
        status.text = "🔀 Claude가 내용을 읽고 이야기 순서를 맞추는 중…"
        val snapshot = pages.toList()
        worker.execute {
            val result = try { Result.success(Orderer.order(key, snapshot)) } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                busy = false
                result.onSuccess { ids ->
                    val idx = ids.withIndex().associate { it.value to it.index }
                    pages.forEach { it.seq = idx[it.id] ?: (ids.size + pages.indexOf(it)) }
                    PageStore.sort(pages)
                    PageStore.saveBook(this, book, pages)
                    refresh()
                    status.text = "이야기 순서대로 정리했어요. 틀린 곳은 길게 눌러 옮길 수 있어요."
                }.onFailure { e ->
                    status.text = (e as? Orderer.OrderError)?.message ?: "순서를 정하지 못했어요. 다시 눌러 주세요."
                }
                after?.invoke()
            }
        }
    }

    private fun editPage(p: Page) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun field(hint: String, value: String, multi: Boolean): EditText = EditText(this).apply {
            this.hint = hint
            setText(value)
            if (multi) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 6
                maxLines = 14
            } else {
                inputType = InputType.TYPE_CLASS_TEXT
            }
            box.addView(this)
        }
        val title = field("제목", p.title, false)
        val page = field("쪽 번호 (예: 43쪽)", p.page, false)
        val text = field("페이지 글 (잘못 읽힌 글자를 고쳐 주세요)", p.text, true)
        AlertDialog.Builder(this)
            .setTitle("페이지 고치기")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("저장") { _, _ ->
                p.title = title.text.toString().trim().ifEmpty { p.title }
                p.page = page.text.toString().trim()
                p.text = text.text.toString().trim().ifEmpty { p.text }
                PageStore.sort(pages)
                PageStore.saveBook(this, book, pages)
                refresh()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun confirmDelete(p: Page) {
        AlertDialog.Builder(this)
            .setMessage("‘${p.title}’ 페이지를 지울까요?")
            .setPositiveButton("지우기") { _, _ ->
                pages.remove(p)
                PageStore.deleteThumb(p)
                PageStore.saveBook(this, book, pages)
                refresh()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    inner class PageAdapter : BaseAdapter() {
        private val cache = HashMap<String, Bitmap?>()
        override fun getCount() = pages.size
        override fun getItem(position: Int) = pages[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_page, parent, false)
            val p = pages[position]
            v.findViewById<TextView>(R.id.title).text = "${position + 1}. ${p.title}"
            v.findViewById<TextView>(R.id.page).text =
                p.page.ifEmpty { "쪽 번호 없음" } + if (p.verified) " · ✓ 사진과 확인" else " · 확인 전"
            val img = v.findViewById<ImageView>(R.id.thumb)
            img.setImageBitmap(cache.getOrPut(p.image) { BitmapFactory.decodeFile(p.image) })
            v.findViewById<MaterialButton>(R.id.play).setOnClickListener { openReader(position, autoplay = true) }
            return v
        }
    }
}
