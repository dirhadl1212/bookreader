package com.pungcha.bookreader

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import java.util.Locale
import kotlin.math.roundToInt

/** 목소리·속도 설정 (첫 화면과 읽기 화면에서 같이 씀) */
object Voices {
    const val PREFS = "settings"

    fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun rate(c: Context) = prefs(c).getFloat("rate", 0.95f)

    /** 고른 음성 엔진 (삼성·구글 등). null = 휴대폰 기본 엔진 */
    fun engine(c: Context): String? = prefs(c).getString("engine", null)

    /** 고른 엔진으로 음성을 만든다 */
    fun create(c: Context, l: TextToSpeech.OnInitListener): TextToSpeech =
        engine(c)?.let { TextToSpeech(c, l, it) } ?: TextToSpeech(c, l)

    private fun engineLabel(e: TextToSpeech.EngineInfo): String {
        val n = e.name.lowercase(Locale.ROOT)
        return when {
            n.contains("samsung") -> "삼성 음성 엔진"
            n.contains("google") -> "구글 음성 엔진"
            else -> e.label ?: e.name
        }
    }
    fun setRate(c: Context, r: Float) {
        prefs(c).edit().putFloat("rate", ((r * 20).roundToInt() / 20f).coerceIn(0.6f, 1.5f)).apply()
    }
    fun rateLabel(r: Float) = String.format(Locale.KOREA, "%.2f배", r).replace("0배", "배")

    fun korean(tts: TextToSpeech): List<Voice> {
        val all = try { tts.voices } catch (_: Exception) { null } ?: emptySet()
        return all.filter {
            it.locale.language == "ko" && !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
        }.sortedWith(compareByDescending<Voice> { gender(it) }.thenBy { it.isNetworkConnectionRequired }.thenBy { it.name })
    }

    /** 1 = 여자, -1 = 남자, 0 = 모름 (구글·삼성 음성 이름 규칙으로 짐작) */
    fun gender(v: Voice): Int {
        val n = v.name.lowercase(Locale.ROOT)
        return when {
            n.contains("female") || n.contains("-ism") || n.contains("-kob") || n.contains("smtf") || n.contains("yuna") -> 1
            n.contains("male") || n.contains("-koc") || n.contains("-kod") || n.contains("smtm") -> -1
            else -> 0
        }
    }

    fun labels(vs: List<Voice>): List<String> {
        var f = 0; var m = 0; var u = 0
        return vs.map {
            val base = when (gender(it)) {
                1 -> "여자 목소리 ${++f}"
                -1 -> "남자 목소리 ${++m}"
                else -> "목소리 ${++u}"
            }
            base + if (it.isNetworkConnectionRequired) " (인터넷 필요)" else ""
        }
    }

    /** 자연스러운 목소리(Supertonic)를 쓰는지 */
    fun useSupertonic(c: Context) = prefs(c).getString("mode", "phone") == "supertonic"
    fun stVoice(c: Context) = prefs(c).getString("st_voice", "F1") ?: "F1"

    fun narrator(c: Context, vs: List<Voice>): Voice? =
        vs.firstOrNull { it.name == prefs(c).getString("voice", null) } ?: vs.firstOrNull()

    /**
     * 목소리·속도 설정 창. tts는 이미 준비(onInit 성공)된 것을 넘긴다.
     * onClose(engineChanged): 창을 닫을 때. 엔진을 바꿨으면 true → 부른 쪽에서 음성을 새로 만들고 창을 다시 연다
     */
    fun showDialog(a: Activity, tts: TextToSpeech, onClose: (Boolean) -> Unit) {
        var engineChanged = false
        var dialog: AlertDialog? = null
        val vs = korean(tts)
        val d = a.resources.displayMetrics.density
        val pad = (20 * d).toInt()
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * d).toInt(), pad, 0)
        }
        // 목소리 종류: 휴대폰 목소리 / 자연스러운 목소리(Supertonic)
        val st = useSupertonic(a)
        box.addView(TextView(a).apply { text = "목소리 종류"; textSize = 15f })
        val modeGroup = android.widget.RadioGroup(a)
        val rbPhone = android.widget.RadioButton(a).apply { id = android.view.View.generateViewId(); text = "휴대폰 목소리 (기본)" }
        val rbSt = android.widget.RadioButton(a).apply { id = android.view.View.generateViewId(); text = "자연스러운 목소리 (Supertonic, 처음 한 번 약 400MB 내려받기)" }
        modeGroup.addView(rbPhone); modeGroup.addView(rbSt)
        modeGroup.check(if (st) rbSt.id else rbPhone.id)
        modeGroup.setOnCheckedChangeListener { _, id ->
            val want = if (id == rbSt.id) "supertonic" else "phone"
            if ((want == "supertonic") != st) {
                prefs(a).edit().putString("mode", want).apply()
                engineChanged = true // 창을 새로 열어 그 종류의 설정을 보여 준다
                dialog?.dismiss()
            }
        }
        box.addView(modeGroup)

        // 자연스러운 목소리: 내려받기 상태
        var stStatus: TextView? = null
        if (st) {
            val stLabel = TextView(a).apply { textSize = 14f; setPadding(0, (6 * d).toInt(), 0, 0) }
            stStatus = stLabel
            box.addView(stLabel)
            val dl = MaterialButton(a)
            fun refreshSt() {
                val ready = Supertonic.isReady(a)
                stLabel.text = if (ready) "✓ 자연스러운 목소리 준비 완료 (휴대폰 안에서 만들어요, 인터넷 필요 없음)"
                    else "아직 내려받지 않았어요. 와이파이에서 내려받아 주세요 (약 400MB, 한 번만)."
                dl.text = if (ready) "🗑 내려받은 목소리 지우기" else "⬇ 자연스러운 목소리 내려받기"
            }
            refreshSt()
            dl.setOnClickListener {
                if (Supertonic.isReady(a)) {
                    AlertDialog.Builder(a).setMessage("내려받은 목소리(약 400MB)를 지울까요? 다시 쓰려면 또 내려받아야 해요.")
                        .setPositiveButton("지우기") { _, _ -> Supertonic.delete(a); refreshSt() }
                        .setNegativeButton("취소", null).show()
                } else {
                    downloadDialog(a) { refreshSt() }
                }
            }
            box.addView(dl)
            val cmp = MaterialButton(a).apply { text = "🎧 10가지 목소리 한 번에 비교하기" }
            cmp.setOnClickListener {
                if (!Supertonic.isReady(a)) { stLabel.text = "먼저 자연스러운 목소리를 내려받아 주세요."; return@setOnClickListener }
                dialog?.dismiss()
                compareDialog(a)
            }
            box.addView(cmp)
        }

        // 음성 엔진 고르기 (갤럭시는 '삼성 음성 엔진'이 더 자연스러운 경우가 많음)
        val engines = if (st) emptyList() else try { tts.engines } catch (_: Exception) { emptyList() }
        if (engines.size > 1) {
            box.addView(TextView(a).apply { text = "음성 엔진 (바꾸면 목소리 목록이 새로 나와요)"; textSize = 15f })
            val es = Spinner(a)
            es.adapter = ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, engines.map { engineLabel(it) })
            val curEngine = try { tts.defaultEngine } catch (_: Exception) { null }
            val now = engine(a) ?: curEngine
            val ei = engines.indexOfFirst { it.name == now }
            if (ei >= 0) es.setSelection(ei)
            es.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                var first = true
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                    if (first) { first = false; return } // 창이 열릴 때 자동으로 한 번 불리는 것은 무시
                    val chosen = engines[pos].name
                    if (chosen != now) {
                        prefs(a).edit().putString("engine", chosen).remove("voice").apply()
                        engineChanged = true
                        dialog?.dismiss()
                    }
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
            box.addView(es)
        }
        box.addView(TextView(a).apply { text = "읽어 주는 목소리 (여자 목소리를 골라 주세요)"; textSize = 15f; setPadding(0, (10 * d).toInt(), 0, 0) })
        val spinner = Spinner(a)
        if (st) {
            spinner.adapter = ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, Supertonic.VOICES.map { Supertonic.voiceLabel(it) })
            spinner.setSelection(Supertonic.VOICES.indexOf(stVoice(a)).coerceAtLeast(0))
        } else {
            spinner.adapter = ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, labels(vs).ifEmpty { listOf("기본 목소리") })
            val sel = vs.indexOfFirst { it.name == narrator(a, vs)?.name }
            if (sel >= 0) spinner.setSelection(sel)
        }
        box.addView(spinner)

        // 속도
        val speedLabel = TextView(a).apply { textSize = 15f; setPadding(0, (12 * d).toInt(), 0, 0) }
        val bar = SeekBar(a).apply { max = 18 }
        var r = rate(a)
        fun show() { speedLabel.text = "읽는 속도: ${rateLabel(r)}  (왼쪽 느리게 · 오른쪽 빠르게)" }
        bar.progress = ((r - 0.6f) / 0.05f).roundToInt().coerceIn(0, 18)
        show()
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { r = 0.6f + p * 0.05f; show() }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        box.addView(speedLabel); box.addView(bar)

        val test = MaterialButton(a).apply { text = "🔊 이 목소리·속도로 들어 보기" }
        val sample = "안녕하세요. 지금부터 책을 읽어 줄게요. 이 목소리 어때요?"
        test.setOnClickListener {
            if (st) {
                if (!Supertonic.isReady(a)) { stStatus?.text = "먼저 자연스러운 목소리를 내려받아 주세요."; return@setOnClickListener }
                val v = Supertonic.VOICES[spinner.selectedItemPosition]
                val speed = (r * 1.05f).coerceIn(0.7f, 1.7f)
                test.isEnabled = false
                stStatus?.text = if (Supertonic.loaded) "목소리 만드는 중…" else "목소리 준비 중… (처음 한 번은 조금 걸려요)"
                Thread {
                    val res = try {
                        val wav = Supertonic.synth(a.applicationContext, sample, v, speed)
                        val f = java.io.File(a.cacheDir, "voice_test.wav")
                        Supertonic.writeWav(f, wav)
                        Result.success(f)
                    } catch (e: Throwable) { Result.failure(e) }
                    a.runOnUiThread {
                        test.isEnabled = true
                        res.onSuccess { f ->
                            stStatus?.text = "✓ 자연스러운 목소리 준비 완료"
                            try {
                                val mp = android.media.MediaPlayer()
                                mp.setDataSource(f.path)
                                mp.setOnCompletionListener { it.release() }
                                mp.prepare(); mp.start()
                            } catch (_: Exception) {}
                        }.onFailure { e -> stStatus?.text = "목소리를 만들지 못했어요: ${e.message}" }
                    }
                }.start()
                return@setOnClickListener
            }
            vs.getOrNull(spinner.selectedItemPosition)?.let { tts.setVoice(it) }
            tts.setPitch(1.0f); tts.setSpeechRate(r)
            tts.speak(sample, TextToSpeech.QUEUE_FLUSH, null, "test")
        }
        box.addView(test)

        val p = prefs(a)
        val act = CheckBox(a).apply { text = "인물 대사는 목소리를 바꿔 실감 나게 읽기"; isChecked = p.getBoolean("act", true) }
        val auto = CheckBox(a).apply { text = "한 페이지가 끝나면 다음 페이지 이어 읽기"; isChecked = p.getBoolean("auto", true) }
        box.addView(act); box.addView(auto)
        box.addView(TextView(a).apply {
            text = if (st) "자연스러운 목소리는 문장마다 휴대폰이 직접 소리를 만들어서, 처음 읽을 때 조금 기다릴 수 있어요. 한 번 만든 소리는 저장돼서 다시 들을 땐 바로 나와요."
                else "목소리가 적거나 어색하면 ‘음성 설정 열기’에서 Google 음성 서비스를 고르고 한국어 음성 데이터를 받아 주세요."
            textSize = 13f
            setPadding(0, (8 * d).toInt(), 0, 0)
        })

        dialog = AlertDialog.Builder(a)
            .setTitle("🔊 목소리·속도")
            .setView(ScrollView(a).apply { addView(box) })
            .setPositiveButton("저장") { _, _ ->
                val e = p.edit()
                if (st) e.putString("st_voice", Supertonic.VOICES[spinner.selectedItemPosition])
                else vs.getOrNull(spinner.selectedItemPosition)?.let { e.putString("voice", it.name) }
                e.putBoolean("act", act.isChecked).putBoolean("auto", auto.isChecked).apply()
                setRate(a, r)
            }
            .setNeutralButton("음성 설정 열기") { _, _ ->
                try { a.startActivity(Intent("com.android.settings.TTS_SETTINGS")) } catch (_: Exception) {}
            }
            .setNegativeButton("취소", null)
            .setOnDismissListener { tts.stop(); onClose(engineChanged) }
            .show()
    }

    /**
     * 10가지 목소리를 같은 동화 문장으로 들어 보고 고르는 화면.
     * 처음 누를 때 휴대폰이 소리를 만들고, 만든 소리는 저장해 두어 다시 누르면 바로 나온다.
     */
    fun compareDialog(a: Activity) {
        val d = a.resources.displayMetrics.density
        val pad = (16 * d).toInt()
        val sample = "옛날 옛적, 바람 부는 들판 위에 키 큰 풍차 하나가 살았어요. " +
            "“안녕? 오늘은 어떤 이야기를 들려줄까?” 풍차가 빙글빙글 돌며 물었지요."
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val info = TextView(a).apply {
            text = "▶를 눌러 들어 보세요. 처음 한 번은 목소리를 만드느라 몇 초 걸려요.\n마음에 드는 목소리의 ‘고르기’를 누르면 해설 목소리로 정해져요."
            textSize = 14f
        }
        box.addView(info)
        var player: android.media.MediaPlayer? = null
        var dlg: AlertDialog? = null
        val chosen = stVoice(a)
        val speed = (rate(a) * 1.05f).coerceIn(0.7f, 1.7f)
        Supertonic.VOICES.forEach { v ->
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, (6 * d).toInt(), 0, 0)
            }
            val name = TextView(a).apply {
                text = Supertonic.voiceLabel(v) + if (v == chosen) "  ✔ 지금" else ""
                textSize = 16f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val play = MaterialButton(a).apply { text = "▶" }
            val pick = MaterialButton(a, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { text = "고르기" }
            play.setOnClickListener {
                play.isEnabled = false
                play.text = "…"
                info.text = Supertonic.voiceLabel(v) + " 만드는 중…"
                Thread {
                    val res = try {
                        val f = java.io.File(a.cacheDir, "voice_cmp_${v}_${speed}.wav")
                        if (!f.exists()) Supertonic.writeWav(f, Supertonic.synth(a.applicationContext, sample, v, speed))
                        Result.success(f)
                    } catch (e: Throwable) { Result.failure(e) }
                    a.runOnUiThread {
                        play.isEnabled = true
                        play.text = "▶"
                        res.onSuccess { f ->
                            info.text = Supertonic.voiceLabel(v) + " 듣는 중"
                            try { player?.release() } catch (_: Exception) {}
                            try {
                                player = android.media.MediaPlayer().apply {
                                    setDataSource(f.path); prepare(); start()
                                }
                            } catch (_: Exception) {}
                        }.onFailure { e -> info.text = "목소리를 만들지 못했어요: ${e.message}" }
                    }
                }.start()
            }
            pick.setOnClickListener {
                prefs(a).edit().putString("st_voice", v).apply()
                Toast.makeText(a, Supertonic.voiceLabel(v) + "로 정했어요.", Toast.LENGTH_SHORT).show()
                dlg?.dismiss()
            }
            row.addView(name); row.addView(play); row.addView(pick)
            box.addView(row)
        }
        dlg = AlertDialog.Builder(a)
            .setTitle("🎧 목소리 비교")
            .setView(ScrollView(a).apply { addView(box) })
            .setNegativeButton("닫기", null)
            .setOnDismissListener { try { player?.release() } catch (_: Exception) {} }
            .show()
    }

    /** 자연스러운 목소리 내려받기 (진행 막대, 중간에 멈춰도 이어받기) */
    private fun downloadDialog(a: Activity, done: () -> Unit) {
        val d = a.resources.displayMetrics.density
        val bar = android.widget.ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val label = TextView(a).apply { text = "준비 중…"; textSize = 14f }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * d).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(label); addView(bar)
        }
        var cancelled = false
        val dlg = AlertDialog.Builder(a)
            .setTitle("자연스러운 목소리 내려받는 중")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("멈추기") { _, _ -> cancelled = true }
            .show()
        Thread {
            val res = try {
                Supertonic.download(a.applicationContext, { cancelled }) { got, total ->
                    val pct = (got * 100 / total).toInt().coerceIn(0, 100)
                    a.runOnUiThread {
                        bar.progress = pct
                        label.text = "${got / (1024 * 1024)}MB / 약 ${total / (1024 * 1024)}MB"
                    }
                }
                Result.success(Unit)
            } catch (e: Throwable) { Result.failure(e) }
            a.runOnUiThread {
                try { dlg.dismiss() } catch (_: Exception) {}
                res.onFailure { e ->
                    if (e !is InterruptedException) {
                        AlertDialog.Builder(a).setMessage("내려받다가 멈췄어요: ${e.message}\n다시 누르면 받은 데까지 이어서 받아요.")
                            .setPositiveButton("확인", null).show()
                    }
                }
                done()
            }
        }.start()
    }
}
