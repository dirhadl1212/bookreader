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
        // 음성 엔진 고르기 (갤럭시는 '삼성 음성 엔진'이 더 자연스러운 경우가 많음)
        val engines = try { tts.engines } catch (_: Exception) { emptyList() }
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
        spinner.adapter = ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, labels(vs).ifEmpty { listOf("기본 목소리") })
        val sel = vs.indexOfFirst { it.name == narrator(a, vs)?.name }
        if (sel >= 0) spinner.setSelection(sel)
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
        test.setOnClickListener {
            vs.getOrNull(spinner.selectedItemPosition)?.let { tts.setVoice(it) }
            tts.setPitch(1.0f); tts.setSpeechRate(r)
            tts.speak("안녕하세요. 지금부터 책을 읽어 줄게요. 이 목소리 어때요?", TextToSpeech.QUEUE_FLUSH, null, "test")
        }
        box.addView(test)

        val p = prefs(a)
        val act = CheckBox(a).apply { text = "인물 대사는 목소리를 바꿔 실감 나게 읽기"; isChecked = p.getBoolean("act", true) }
        val auto = CheckBox(a).apply { text = "한 페이지가 끝나면 다음 페이지 이어 읽기"; isChecked = p.getBoolean("auto", true) }
        box.addView(act); box.addView(auto)
        box.addView(TextView(a).apply {
            text = "목소리가 적거나 어색하면 ‘음성 설정 열기’에서 Google 음성 서비스를 고르고 한국어 음성 데이터를 받아 주세요."
            textSize = 13f
            setPadding(0, (8 * d).toInt(), 0, 0)
        })

        dialog = AlertDialog.Builder(a)
            .setTitle("🔊 목소리·속도")
            .setView(ScrollView(a).apply { addView(box) })
            .setPositiveButton("저장") { _, _ ->
                val e = p.edit()
                vs.getOrNull(spinner.selectedItemPosition)?.let { e.putString("voice", it.name) }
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
}
