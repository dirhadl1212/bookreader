package com.pungcha.bookreader

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Random

/**
 * Supertonic 3 (Supertone, 모델: OpenRAIL-M / 예제 코드: MIT) — 휴대폰 안에서 돌아가는 자연스러운 한국어 목소리.
 * 공식 Java 예제(supertone-inc/supertonic/java/Helper.java)의 흐름을 그대로 옮겼다:
 *   글자 → 길이 예측(duration_predictor) → 글 인코딩(text_encoder)
 *   → 잡음에서 목소리 특징을 여러 번 다듬기(vector_estimator) → 소리 만들기(vocoder)
 * 처음 한 번 모델(약 400MB)을 내려받아 앱 폴더에 보관한다.
 */
object Supertonic {
    private const val REV = "aafc6e32416a594460b32413efc49d7fe4ce6d46"
    private const val BASE = "https://huggingface.co/supertone-oss-archive/supertonic-3/resolve/$REV/"
    private val MODEL_FILES = listOf(
        "onnx/tts.json", "onnx/unicode_indexer.json",
        "onnx/duration_predictor.onnx", "onnx/text_encoder.onnx",
        "onnx/vocoder.onnx", "onnx/vector_estimator.onnx",
    )
    val VOICES = listOf("F1", "F2", "F3", "F4", "F5", "M1", "M2", "M3", "M4", "M5")
    const val APPROX_BYTES = 400L * 1024 * 1024
    private const val TOTAL_STEP = 8

    fun voiceLabel(v: String): String =
        if (v.startsWith("F")) "여자 목소리 ${v.drop(1)}" else "남자 목소리 ${v.drop(1)}"

    fun dir(c: Context) = File(c.filesDir, "supertonic")
    private fun files(c: Context) = MODEL_FILES.map { File(dir(c), it) } + VOICES.map { File(dir(c), "voice_styles/$it.json") }
    fun isReady(c: Context) = File(dir(c), "ready").exists() && files(c).all { it.exists() }

    // ---------------- 내려받기 ----------------

    /** 모델과 목소리를 내려받는다 (이어받기 지원). 백그라운드 스레드에서 호출. */
    fun download(c: Context, cancelled: () -> Boolean, progress: (Long, Long) -> Unit) {
        val list = MODEL_FILES + VOICES.map { "voice_styles/$it.json" }
        var doneBefore = 0L
        for (rel in list) {
            if (cancelled()) throw InterruptedException()
            val out = File(dir(c), rel)
            if (out.exists()) { doneBefore += out.length(); progress(doneBefore, APPROX_BYTES); continue }
            out.parentFile?.mkdirs()
            val part = File(out.path + ".part")
            var have = if (part.exists()) part.length() else 0L
            val conn = URL(BASE + rel).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 20000
            conn.readTimeout = 60000
            if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
            val code = conn.responseCode
            if (code !in 200..299) { conn.disconnect(); throw RuntimeException("내려받기 실패 ($code)") }
            if (code == 200) have = 0 // 이어받기를 지원하지 않으면 처음부터
            RandomAccessFile(part, "rw").use { raf ->
                raf.setLength(have); raf.seek(have)
                conn.inputStream.use { input ->
                    val buf = ByteArray(256 * 1024)
                    var got = have
                    var lastReport = 0L
                    while (true) {
                        if (cancelled()) throw InterruptedException()
                        val n = input.read(buf)
                        if (n < 0) break
                        raf.write(buf, 0, n)
                        got += n
                        if (got - lastReport > 1_000_000) { lastReport = got; progress(doneBefore + got, APPROX_BYTES) }
                    }
                }
            }
            conn.disconnect()
            if (!part.renameTo(out)) throw RuntimeException("파일 저장 실패")
            doneBefore += out.length()
            progress(doneBefore, APPROX_BYTES)
        }
        File(dir(c), "ready").writeText("ok")
    }

    fun delete(c: Context) {
        unload()
        dir(c).deleteRecursively()
    }

    // ---------------- 모델 불러오기 ----------------

    private var env: OrtEnvironment? = null
    private var dp: OrtSession? = null
    private var enc: OrtSession? = null
    private var est: OrtSession? = null
    private var voc: OrtSession? = null
    private var indexer: LongArray = LongArray(0)
    private var sampleRate = 44100
    private var baseChunk = 512
    private var compress = 6
    private var latentDim = 24
    private val styles = HashMap<String, Pair<OnnxTensor, OnnxTensor>>()
    val loaded get() = voc != null

    @Synchronized
    private fun ensureLoaded(c: Context) {
        if (voc != null) return
        val d = File(dir(c), "onnx")
        val e = OrtEnvironment.getEnvironment()
        val cfg = JSONObject(File(d, "tts.json").readText())
        sampleRate = cfg.getJSONObject("ae").getInt("sample_rate")
        baseChunk = cfg.getJSONObject("ae").getInt("base_chunk_size")
        compress = cfg.getJSONObject("ttl").getInt("chunk_compress_factor")
        latentDim = cfg.getJSONObject("ttl").getInt("latent_dim")
        val idx = JSONArray(File(d, "unicode_indexer.json").readText())
        indexer = LongArray(idx.length()) { idx.getLong(it) }
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        dp = e.createSession(File(d, "duration_predictor.onnx").path, opts)
        enc = e.createSession(File(d, "text_encoder.onnx").path, opts)
        est = e.createSession(File(d, "vector_estimator.onnx").path, opts)
        voc = e.createSession(File(d, "vocoder.onnx").path, opts)
        env = e
    }

    @Synchronized
    fun unload() {
        styles.values.forEach { it.first.close(); it.second.close() }
        styles.clear()
        listOf(dp, enc, est, voc).forEach { try { it?.close() } catch (_: Exception) {} }
        dp = null; enc = null; est = null; voc = null
    }

    private fun style(c: Context, voice: String): Pair<OnnxTensor, OnnxTensor> = styles.getOrPut(voice) {
        val root = JSONObject(File(dir(c), "voice_styles/$voice.json").readText())
        fun tensor(key: String): OnnxTensor {
            val o = root.getJSONObject(key)
            val dims = o.getJSONArray("dims")
            val d1 = dims.getLong(1); val d2 = dims.getLong(2)
            val flat = FloatArray((d1 * d2).toInt())
            var i = 0
            val data = o.getJSONArray("data")
            for (b in 0 until data.length()) {
                val rows = data.getJSONArray(b)
                for (r in 0 until rows.length()) {
                    val row = rows.getJSONArray(r)
                    for (k in 0 until row.length()) flat[i++] = row.getDouble(k).toFloat()
                }
            }
            return OnnxTensor.createTensor(env, FloatBuffer.wrap(flat), longArrayOf(1, d1, d2))
        }
        tensor("style_ttl") to tensor("style_dp")
    }

    // ---------------- 글자 다듬기 (공식 예제와 같은 규칙) ----------------

    private fun preprocess(raw: String): String {
        var t = Normalizer.normalize(raw, Normalizer.Form.NFKD)
        t = t.codePoints().filter { cp ->
            !((cp in 0x1F600..0x1F64F) || (cp in 0x1F300..0x1F5FF) || (cp in 0x1F680..0x1F6FF) ||
                (cp in 0x1F700..0x1F7FF) || (cp in 0x1F780..0x1F7FF) || (cp in 0x1F800..0x1F8FF) ||
                (cp in 0x1F900..0x1F9FF) || (cp in 0x1FA00..0x1FA6F) || (cp in 0x1FA70..0x1FAFF) ||
                (cp in 0x2600..0x26FF) || (cp in 0x2700..0x27BF) || (cp in 0x1F1E6..0x1F1FF))
        }.toArray().let { String(it, 0, it.size) }
        val rep = mapOf(
            "–" to "-", "‑" to "-", "—" to "-", "_" to " ",
            "“" to "\"", "”" to "\"", "‘" to "'", "’" to "'",
            "´" to "'", "`" to "'", "[" to " ", "]" to " ", "|" to " ", "/" to " ", "#" to " ",
            "→" to " ", "←" to " ",
        )
        rep.forEach { (a, b) -> t = t.replace(a, b) }
        t = t.replace(Regex("[♥☆♡©\\\\]"), "")
        t = t.replace("@", " at ")
        t = t.replace(" ,", ",").replace(" .", ".").replace(" !", "!").replace(" ?", "?")
            .replace(" ;", ";").replace(" :", ":").replace(" '", "'")
        while (t.contains("\"\"")) t = t.replace("\"\"", "\"")
        while (t.contains("''")) t = t.replace("''", "'")
        t = t.replace(Regex("\\s+"), " ").trim()
        if (!Regex(".*[.!?;:,'\"“”‘’)\\]}…。」』】〉》›»]$").matches(t)) t += "."
        return "<ko>$t</ko>"
    }

    /** 한국어는 한 번에 120자 정도까지 → 문장 단위로 나눈다 */
    private fun chunks(text: String, maxLen: Int = 120): List<String> {
        val out = mutableListOf<String>()
        val sentences = text.trim().split(Regex("(?<=[.!?])\\s+"))
        val cur = StringBuilder()
        fun flush() { if (cur.isNotBlank()) out.add(cur.toString().trim()); cur.setLength(0) }
        for (s0 in sentences) {
            val s = s0.trim()
            if (s.isEmpty()) continue
            if (s.length > maxLen) {
                flush()
                val words = s.split(Regex("\\s+"))
                for (w in words) {
                    if (cur.length + w.length + 1 > maxLen && cur.isNotEmpty()) flush()
                    if (cur.isNotEmpty()) cur.append(' ')
                    cur.append(w)
                }
                flush()
                continue
            }
            if (cur.length + s.length + 1 > maxLen && cur.isNotEmpty()) flush()
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(s)
        }
        flush()
        return out.ifEmpty { listOf(text) }
    }

    // ---------------- 소리 만들기 ----------------

    /** 글 한 덩어리를 소리(-1~1 실수 배열)로 만든다. 백그라운드 스레드에서 호출. */
    @Synchronized
    fun synth(c: Context, text: String, voice: String, speed: Float): FloatArray {
        ensureLoaded(c)
        val e = env!!
        val st = style(c, voice)
        val parts = chunks(text)
        val silence = FloatArray((0.3f * sampleRate).toInt())
        val pieces = mutableListOf<FloatArray>()
        parts.forEachIndexed { i, p ->
            if (i > 0) pieces.add(silence)
            pieces.add(infer(e, p, st, speed))
        }
        val total = pieces.sumOf { it.size }
        val out = FloatArray(total)
        var o = 0
        pieces.forEach { System.arraycopy(it, 0, out, o, it.size); o += it.size }
        return out
    }

    val rate get() = sampleRate

    private fun infer(e: OrtEnvironment, text: String, st: Pair<OnnxTensor, OnnxTensor>, speed: Float): FloatArray {
        val cps = preprocess(text).codePoints().toArray()
        val ids = LongArray(cps.size) { i -> if (cps[i] < indexer.size) indexer[cps[i]] else 0L }
        val n = ids.size
        val textIds = OnnxTensor.createTensor(e, LongBuffer.wrap(ids), longArrayOf(1, n.toLong()))
        val textMask = OnnxTensor.createTensor(e, FloatBuffer.wrap(FloatArray(n) { 1f }), longArrayOf(1, 1, n.toLong()))
        try {
            // 1) 길이 예측
            val dpOut = dp!!.run(mapOf("text_ids" to textIds, "style_dp" to st.second, "text_mask" to textMask))
            val dv = dpOut.get(0).value
            val duration = (if (dv is Array<*>) (dv[0] as FloatArray)[0] else (dv as FloatArray)[0]) / speed
            dpOut.close()

            // 2) 글 인코딩
            val encOut = enc!!.run(mapOf("text_ids" to textIds, "style_ttl" to st.first, "text_mask" to textMask))
            val textEmb = encOut.get(0) as OnnxTensor

            // 3) 잡음에서 시작해 여러 번 다듬기
            val wavLen = (duration * sampleRate).toLong()
            val chunkSize = baseChunk * compress
            val latentLen = ((wavLen + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)
            val dim = latentDim * compress
            val rng = Random()
            var xt = FloatArray(dim * latentLen) { rng.nextGaussian().toFloat() }
            val latentMask = FloatArray(latentLen) { 1f }
            val maskT = { OnnxTensor.createTensor(e, FloatBuffer.wrap(latentMask), longArrayOf(1, 1, latentLen.toLong())) }
            val total = OnnxTensor.createTensor(e, floatArrayOf(TOTAL_STEP.toFloat()))
            for (step in 0 until TOTAL_STEP) {
                val cur = OnnxTensor.createTensor(e, floatArrayOf(step.toFloat()))
                val noisy = OnnxTensor.createTensor(e, FloatBuffer.wrap(xt), longArrayOf(1, dim.toLong(), latentLen.toLong()))
                val lm = maskT()
                val tm = OnnxTensor.createTensor(e, FloatBuffer.wrap(FloatArray(n) { 1f }), longArrayOf(1, 1, n.toLong()))
                val r = est!!.run(mapOf(
                    "noisy_latent" to noisy, "text_emb" to textEmb, "style_ttl" to st.first,
                    "latent_mask" to lm, "text_mask" to tm, "current_step" to cur, "total_step" to total,
                ))
                xt = flatten3((r.get(0) as OnnxTensor))
                r.close(); cur.close(); noisy.close(); lm.close(); tm.close()
            }
            total.close()
            encOut.close()

            // 4) 소리 만들기
            val lat = OnnxTensor.createTensor(e, FloatBuffer.wrap(xt), longArrayOf(1, dim.toLong(), latentLen.toLong()))
            val vr = voc!!.run(mapOf("latent" to lat))
            val wv = vr.get(0).value
            val wav = if (wv is Array<*>) wv[0] as FloatArray else wv as FloatArray
            vr.close(); lat.close()
            val keep = (sampleRate * duration).toInt().coerceIn(0, wav.size)
            return wav.copyOf(keep)
        } finally {
            textIds.close(); textMask.close()
        }
    }

    private fun flatten3(t: OnnxTensor): FloatArray {
        val fb = t.floatBuffer
        val out = FloatArray(fb.remaining())
        fb.get(out)
        return out
    }

    // ---------------- 저장 ----------------

    fun writeWav(f: File, wav: FloatArray, sr: Int = sampleRate) {
        val data = ByteBuffer.allocate(wav.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        wav.forEach { data.putShort((it.coerceIn(-1f, 1f) * 32767).toInt().toShort()) }
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + wav.size * 2); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1)
        h.putInt(sr); h.putInt(sr * 2); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(wav.size * 2)
        FileOutputStream(f).use { it.write(h.array()); it.write(data.array()) }
    }

    fun cacheKey(text: String, voice: String, speed: Float): String {
        val md = MessageDigest.getInstance("SHA-1").digest("$voice|$speed|$text".toByteArray())
        return md.joinToString("") { "%02x".format(it) }.take(24)
    }
}
