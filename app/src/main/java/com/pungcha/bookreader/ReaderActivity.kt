package com.pungcha.bookreader

import android.content.Intent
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

        pages = PageStore.load(this)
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
        tts = TextToSpeech(this, this)
    }

    override fun onDestroy() {
        session++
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
    }

    private fun loadVoices() {
        val all = try { tts.voices } catch (_: Exception) { null } ?: emptySet()
        koVoices = all.filter {
            it.locale.language == "ko" &&
                !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
        }.sortedWith(compareByDescending<Voice> { gender(it) }.thenBy { it.isNetworkConnectionRequired }.thenBy { it.name })
    }

    /** 1 = 여자, -1 = 남자, 0 = 모름 (구글·삼성 음성 이름 규칙으로 짐작) */
    private fun gender(v: Voice): Int {
        val n = v.name.lowercase(Locale.ROOT)
        return when {
            n.contains("female") || n.contains("-ism") || n.contains("-kob") || n.contains("smtf") || n.contains("yuna") -> 1
            n.contains("male") || n.contains("-koc") || n.contains("-kod") || n.contains("smtm") -> -1
            else -> 0
        }
    }

    private fun voiceLabels(): List<String> {
        var f = 0; var m = 0; var u = 0
        return koVoices.map {
            val base = when (gender(it)) {
                1 -> "여자 목소리 ${++f}"
                -1 -> "남자 목소리 ${++m}"
                else -> "목소리 ${++u}"
            }
            base + if (it.isNetworkConnectionRequired) " (인터넷 필요)" else ""
        }
    }

    private fun narratorVoice(): Voice? =
        koVoices.firstOrNull { it.name == prefs.getString("voice", null) } ?: koVoices.firstOrNull()

    private fun rate() = prefs.getFloat("rate", 0.95f)

    private fun setRate(r: Float) {
        val v = (r * 20).roundToInt() / 20f
        prefs.edit().putFloat("rate", v.coerceIn(0.6f, 1.5f)).apply()
        updateSpeedLabel()
    }

    private fun stepRate(dir: Int) {
        val p = (speed.progress + dir).coerceIn(0, 18)
        speed.progress = p
        setRate(0.6f + p * 0.05f)
        if (playing) play(current)
    }

    private fun updateSpeedLabel() {
        speedLabel.text = String.format(Locale.KOREA, "%.2f배", rate()).replace("0배", "배")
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
        tts.stop()
        playing = false
        updatePlayBtn()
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
        loadVoices()
        val pad = dp(20)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, 0)
        }
        box.addView(TextView(this).apply { text = "해설 목소리 (여자 목소리를 골라 주세요)"; textSize = 15f })
        val spinner = Spinner(this)
        val labels = voiceLabels()
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            labels.ifEmpty { listOf("기본 목소리") })
        val sel = koVoices.indexOfFirst { it.name == narratorVoice()?.name }
        if (sel >= 0) spinner.setSelection(sel)
        box.addView(spinner)

        val test = MaterialButton(this).apply { text = "🔊 이 목소리 들어 보기" }
        test.setOnClickListener {
            pause()
            koVoices.getOrNull(spinner.selectedItemPosition)?.let { tts.setVoice(it) }
            tts.setPitch(1.0f); tts.setSpeechRate(rate())
            tts.speak("안녕하세요. 지금부터 책을 읽어 줄게요. 이 목소리 어때요?", TextToSpeech.QUEUE_FLUSH, null, "test")
        }
        box.addView(test)

        val act = CheckBox(this).apply {
            text = "인물 대사는 목소리를 바꿔 실감 나게 읽기"
            isChecked = prefs.getBoolean("act", true)
        }
        val auto = CheckBox(this).apply {
            text = "한 페이지가 끝나면 다음 페이지 이어 읽기"
            isChecked = prefs.getBoolean("auto", true)
        }
        box.addView(act); box.addView(auto)

        box.addView(TextView(this).apply {
            text = "목소리가 적거나 어색하면 ‘음성 설정 열기’에서 Google 음성 서비스를 고르고 한국어 음성 데이터를 받아 주세요. 더 자연스러운 목소리가 생겨요."
            textSize = 13f
            setPadding(0, dp(8), 0, 0)
        })

        AlertDialog.Builder(this)
            .setTitle("🔊 목소리 설정")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("저장") { _, _ ->
                val e = prefs.edit()
                koVoices.getOrNull(spinner.selectedItemPosition)?.let { e.putString("voice", it.name) }
                e.putBoolean("act", act.isChecked).putBoolean("auto", auto.isChecked).apply()
                pause()
            }
            .setNeutralButton("음성 설정 열기") { _, _ ->
                try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) } catch (_: Exception) {}
            }
            .setNegativeButton("취소") { _, _ -> pause() }
            .show()
    }
}
