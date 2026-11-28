package com.pungcha.bookreader

import android.content.Intent
import android.media.MediaPlayer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.TypedValue
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 페이지 글을 휴대폰 음성으로 읽어 준다.
 * - 해설은 고른 목소리(여자 목소리 권장)로, 대사는 인물마다 목소리 높이를 바꿔 실감 나게
 * - 지금 읽는 문장에 색을 칠해 아이가 책과 함께 따라갈 수 있게
 * - 속도는 0.6배 ~ 1.5배, 읽는 도중에 바꿔도 바로 적용
 */
class ReaderActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var tts: TextToSpeech
    private lateinit var prefs: SharedPreferences
    private var ready = false
    private var pendingPlay = false
    private var reopenSettings = false

    private var pages: MutableList<Page> = mutableListOf()
    private var index = 0
    private var segs: List<Segment> = emptyList()
    private val segViews = mutableListOf<TextView>()

    private var current = 0
    private var playing = false
    private var session = 0
    private val main = Handler(Looper.getMainLooper())

    private var koVoices: List<Voice> = emptyList()

    private lateinit var body: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var titleView: TextView
    private lateinit var pageLabel: TextView
    private lateinit var playBtn: MaterialButton
    private lateinit var speed: SeekBar
    private lateinit var speedLabel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_reader)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("settings", MODE_PRIVATE)

        pages = PageStore.load(this).filter { it.book == Books.current(this) }.toMutableList()
        PageStore.sort(pages)
        if (pages.isEmpty()) { finish(); return }
        index = intent.getIntExtra("index", 0).coerceIn(0, pages.size - 1)
        pendingPlay = intent.getBooleanExtra("autoplay", false)

        body = findViewById(R.id.body)
        scroll = findViewById(R.id.scroll)
        titleView = findViewById(R.id.title)
        pageLabel = findViewById(R.id.pageLabel)
        playBtn = findViewById(R.id.play)
        speed = findViewById(R.id.speed)
        speedLabel = findViewById(R.id.speedLabel)

        findViewById<MaterialButton>(R.id.back).setOnClickListener { finish() }
        findViewById<MaterialButton>(R.id.settings).setOnClickListener { showSettings() }
        playBtn.setOnClickListener { if (playing) pause() else play(current) }
        findViewById<MaterialButton>(R.id.prev).setOnClickListener { goTo(index - 1) }
        findViewById<MaterialButton>(R.id.next).setOnClickListener { goTo(index + 1) }

        speed.progress = ((rate() - 0.6f) / 0.05f).roundToInt().coerceIn(0, 18)
        updateSpeedLabel()
        speed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                setRate(0.6f + p * 0.05f)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) { if (playing) play(current) }
        })
        findViewById<MaterialButton>(R.id.slower).setOnClickListener { stepRate(-1) }
        findViewById<MaterialButton>(R.id.faster).setOnClickListener { stepRate(+1) }

        showPage(index)
        tts = Voices.create(this, this)
    }

    override fun onDestroy() {
        session++
        stopSt()
        stExec.shutdownNow()
        if (::tts.isInitialized) { tts.stop(); tts.shutdown() }
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------------- 음성 엔진 ----------------

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            AlertDialog.Builder(this)
                .setMessage("휴대폰 음성 엔진을 찾지 못했어요.\n플레이스토어에서 ‘Google 음성 서비스(Speech Services by Google)’를 설치해 주세요.")
                .setPositiveButton("확인", null).show()
            return
        }
        val r = tts.setLanguage(Locale.KOREAN)
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            AlertDialog.Builder(this)
                .setMessage("휴대폰에 한국어 음성이 없어요. 한국어 음성 데이터를 받아 주세요.")
                .setPositiveButton("받으러 가기") { _, _ ->
                    try { startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)) } catch (_: Exception) {}
                }
                .setNegativeButton("닫기", null).show()
            return
        }
        loadVoices()
        tts.setOnUtteranceProgressListener(listener)
        ready = true
        if (pendingPlay) { pendingPlay = false; play(0) }
        if (reopenSettings) { reopenSettings = false; showSettings() }
    }

    private fun loadVoices() { koVoices = Voices.korean(tts) }

    private fun gender(v: Voice) = Voices.gender(v)

    private fun narratorVoice(): Voice? = Voices.narrator(this, koVoices)

    private fun rate() = Voices.rate(this)

    private fun setRate(r: Float) {
        Voices.setRate(this, r)
        updateSpeedLabel()
    }

    private fun stepRate(dir: Int) {
        val p = (speed.progress + dir).coerceIn(0, 18)
        speed.progress = p
        setRate(0.6f + p * 0.05f)
        if (playing) play(current)
    }

    private fun updateSpeedLabel() {
        speedLabel.text = Voices.rateLabel(rate())
    }

    // ---------------- 읽기 ----------------

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            val (s, i) = parse(utteranceId ?: return) ?: return
            main.post { if (s == session) { current = i; highlight(i) } }
        }

        override fun onDone(utteranceId: String?) {
            val (s, i) = parse(utteranceId ?: return) ?: return
            main.post { if (s == session && i == segs.size - 1) pageFinished() }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) { failed(utteranceId ?: return) }

        override fun onError(utteranceId: String?, errorCode: Int) { failed(utteranceId ?: return) }

        private fun failed(id: String) {
            val (s, _) = parse(id) ?: return
            main.post {
                if (s == session) {
                    playing = false; updatePlayBtn()
                    Toast.makeText(this@ReaderActivity, "읽다가 멈췄어요. ▶를 다시 눌러 주세요.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun parse(id: String): Pair<Int, Int>? {
        val parts = id.split(":")
        if (parts.size != 2) return null
        val s = parts[0].toIntOrNull() ?: return null
        val i = parts[1].toIntOrNull() ?: return null
        return s to i
    }

    private fun play(from: Int) {
        if (Voices.useSupertonic(this)) { playSupertonic(from); return }
        if (!ready) { pendingPlay = true; return }
        if (segs.isEmpty()) return
        val start = from.coerceIn(0, segs.size - 1)
        session++
        val s = session
        playing = true
        updatePlayBtn()
        tts.stop()

        val base = rate()
        val acting = prefs.getBoolean("act", true)
        val narrator = narratorVoice()
        val males = koVoices.filter { gender(it) == -1 && it != narrator }

        for (i in start until segs.size) {
            val g = segs[i]
            var voice = narrator
            var pitch = 1.0f
            var r = base
            if (acting && g.role != 0) {
                // 인물 1: 낮고 느긋하게 / 인물 2: 조금 높고 빠르게
                val male = if (g.role == 1) males.getOrNull(0) else (males.getOrNull(1) ?: males.getOrNull(0))
                if (male != null) {
                    voice = male
                    pitch = if (g.role == 1) 0.88f else 1.12f
                } else {
                    pitch = if (g.role == 1) 0.72f else 1.25f
                }
                r = base * if (g.role == 1) 0.95f else 1.05f
            }
            if (voice != null) tts.setVoice(voice) else tts.setLanguage(Locale.KOREAN)
            tts.setPitch(pitch)
            tts.setSpeechRate(r)
            tts.speak(g.text, if (i == start) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "$s:$i")
            // 문장 사이 짧은 숨
            tts.playSilentUtterance(if (g.role != 0) 350L else 220L, TextToSpeech.QUEUE_ADD, "gap")
        }
        // 다음 재생을 위해 기본값으로 돌려 둔다
        tts.setPitch(1.0f)
        tts.setSpeechRate(base)
    }

    private fun pause() {
        session++
        stopSt()
        if (::tts.isInitialized) tts.stop()
        playing = false
        updatePlayBtn()
    }

    // ---------------- 자연스러운 목소리 (Supertonic, 휴대폰 안에서 만듦) ----------------

    private val stExec = Executors.newSingleThreadExecutor()
    private var stFutures = HashMap<Int, Future<File>>()
    private var stPage = -1
    private var stPlayer: MediaPlayer? = null

    /** 문장 하나를 소리 파일로 (이미 만든 건 다시 쓰기) */
    private fun stFile(i: Int, list: List<Segment>, wait: Boolean): File? {
        val f = synchronized(this) {
            stFutures.getOrPut(i) {
                val g = list[i]
                val acting = prefs.getBoolean("act", true)
                val narr = Voices.stVoice(this)
                val voice = if (acting && g.role != 0) {
                    // 대사: 남자 인물 목소리 두 가지를 번갈아 (해설이 남자 목소리면 여자 목소리로)
                    if (narr.startsWith("M")) (if (g.role == 1) "F2" else "F3") else (if (g.role == 1) "M1" else "M3")
                } else narr
                val mult = if (acting && g.role == 1) 0.95f else if (acting && g.role == 2) 1.05f else 1f
                val speed = (rate() * 1.05f * mult).coerceIn(0.7f, 1.7f)
                val text = g.text
                val ctx = applicationContext
                stExec.submit<File> {
                    val dir = File(cacheDir, "voice").apply { mkdirs() }
                    val out = File(dir, Supertonic.cacheKey(text, voice, speed) + ".wav")
                    if (!out.exists()) {
                        val wav = Supertonic.synth(ctx, text, voice, speed)
                        // 문장 사이 짧은 숨
                        val gap = FloatArray((Supertonic.rate * (if (g.role != 0) 0.35f else 0.25f)).toInt())
                        val tmp = File(dir, out.name + ".tmp")
                        Supertonic.writeWav(tmp, wav + gap)
                        tmp.renameTo(out)
                    }
                    out
                }
            }
        }
        return if (wait) f.get() else null
    }

    private fun playSupertonic(from: Int) {
        if (segs.isEmpty()) return
        if (!Supertonic.isReady(this)) {
            Toast.makeText(this, "자연스러운 목소리를 먼저 내려받아 주세요 (🔊 목소리).", Toast.LENGTH_LONG).show()
            showSettings()
            return
        }
        val start = from.coerceIn(0, segs.size - 1)
        session++
        val s = session
        stopSt()
        if (::tts.isInitialized) tts.stop()
        playing = true
        updatePlayBtn()
        if (stPage != index) { synchronized(this) { stFutures = HashMap() }; stPage = index }
        val list = segs
        if (!Supertonic.loaded) Toast.makeText(this, "목소리를 준비하는 중이에요. 처음 한 번은 조금 걸려요.", Toast.LENGTH_LONG).show()
        Thread {
            try {
                for (i in start until list.size) {
                    if (s != session) return@Thread
                    val f = stFile(i, list, wait = true)!!
                    // 다음 두 문장은 미리 만들어 둔다
                    for (j in 1..2) if (i + j < list.size) stFile(i + j, list, wait = false)
                    if (s != session) return@Thread
                    main.post { if (s == session) { current = i; highlight(i) } }
                    playBlocking(f, s)
                }
                main.post { if (s == session) pageFinished() }
            } catch (e: Exception) {
                main.post {
                    if (s == session) {
                        playing = false; updatePlayBtn()
                        Toast.makeText(this, "자연스러운 목소리로 읽지 못했어요: ${e.cause?.message ?: e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }.start()
    }

    private fun playBlocking(f: File, s: Int) {
        val done = CountDownLatch(1)
        var mine: MediaPlayer? = null
        main.post {
            if (s != session) { done.countDown(); return@post }
            try {
                val mp = MediaPlayer()
                mp.setDataSource(f.path)
                mp.setOnCompletionListener { done.countDown() }
                mp.setOnErrorListener { _, _, _ -> done.countDown(); true }
                mp.prepare()
                mp.start()
                mine = mp
                stPlayer = mp
            } catch (e: Exception) { done.countDown() }
        }
        while (!done.await(200, TimeUnit.MILLISECONDS)) { if (s != session) break }
        main.post {
            val mp = mine ?: return@post
            if (stPlayer === mp) stPlayer = null
            try { mp.release() } catch (_: Exception) {}
        }
    }

    private fun stopSt() {
        try { stPlayer?.stop() } catch (_: Exception) {}
        try { stPlayer?.release() } catch (_: Exception) {}
        stPlayer = null
    }

    private fun pageFinished() {
        playing = false
        current = 0
        highlight(-1)
        updatePlayBtn()
        if (prefs.getBoolean("auto", true) && index < pages.size - 1) {
            playing = true
            updatePlayBtn()
            val s = session
            main.postDelayed({
                if (s == session) { showPage(index + 1); play(0) }
            }, 1200)
        }
    }

    private fun goTo(i: Int) {
        if (i < 0 || i >= pages.size) return
        val wasPlaying = playing
        if (playing) pause()
        showPage(i)
        if (wasPlaying) play(0)
    }

    // ---------------- 화면 ----------------

    private fun showPage(i: Int) {
        index = i
        current = 0
        val p = pages[i]
        titleView.text = p.title
        pageLabel.text = buildString {
            append("${i + 1} / ${pages.size}")
            if (p.page.isNotEmpty()) append(" · ${p.page}")
        }
        segs = Segments.split(p.text)
        while (body.childCount > 1) body.removeViewAt(1)
        segViews.clear()
        val pad = dp(8)
        segs.forEachIndexed { k, g ->
            val tv = TextView(this).apply {
                text = if (g.role == 0) g.text else "“${g.text}”"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setLineSpacing(0f, 1.35f)
                setTextColor(ContextCompat.getColor(this@ReaderActivity, if (g.role == 0) R.color.ink else R.color.quote))
                setPadding(pad, pad / 2, pad, pad / 2)
                setOnClickListener { play(k) }
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(6)
            body.addView(tv, lp)
            segViews.add(tv)
        }
        findViewById<MaterialButton>(R.id.prev).isEnabled = i > 0
        findViewById<MaterialButton>(R.id.next).isEnabled = i < pages.size - 1
        scroll.scrollTo(0, 0)
        updatePlayBtn()
    }

    private fun highlight(k: Int) {
        val hi = ContextCompat.getColor(this, R.color.highlight)
        segViews.forEachIndexed { n, v -> v.setBackgroundColor(if (n == k) hi else 0) }
        segViews.getOrNull(k)?.let { v ->
            scroll.post { scroll.smoothScrollTo(0, (v.top - scroll.height / 3).coerceAtLeast(0)) }
        }
    }

    private fun updatePlayBtn() {
        playBtn.text = if (playing) "⏸ 멈춤" else "▶ 듣기"
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    // ---------------- 목소리 설정 ----------------

    private fun showSettings() {
        if (!ready) {
            Toast.makeText(this, "음성 엔진을 준비하는 중이에요.", Toast.LENGTH_SHORT).show(); return
        }
        pause()
        Voices.showDialog(this, tts) { changed ->
            if (changed) {
                // 엔진을 바꿨으면 음성을 새로 만들고 설정 창을 다시 연다
                ready = false
                tts.shutdown()
                reopenSettings = true
                tts = Voices.create(this, this)
                return@showDialog
            }
            loadVoices()
            speed.progress = ((rate() - 0.6f) / 0.05f).roundToInt().coerceIn(0, 18)
            updateSpeedLabel()
        }
    }
}
