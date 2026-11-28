package com.pungcha.bookreader

import android.graphics.Bitmap
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 휴대폰이 읽은 글(오타가 있을 수 있음)을 Claude가 원본 사진과 대조해서
 * 사진에 인쇄된 글 그대로 바로잡는다. 반드시 백그라운드 스레드에서 호출할 것.
 */
object Verifier {
    // 글자를 정확히 옮기는 일이라 더 꼼꼼한 모델을 먼저 쓴다
    private val MODELS = listOf("claude-sonnet-5-5", "claude-haiku-5-5")

    data class Checked(val text: String, val page: String)

    class VerifyError(msg: String) : Exception(msg)
    private class ModelMissing : Exception()

    fun verify(apiKey: String, photo: Bitmap, phoneText: String): Checked {
        val img = encode(photo)
        val prompt = """
            이 사진은 어린이 책의 한 페이지야. 부모가 아이에게 이 페이지를 소리 내어 읽어 주려고 해.
            아래 '휴대폰이 읽은 글'은 자동 글자 인식 결과라 오타, 빠진 글자, 잘못 끊긴 줄이 있을 수 있어.

            할 일: 사진에 인쇄된 본문을 보고, 인쇄된 그대로 한 글자도 바꾸거나 빼거나 보태지 말고 정확히 옮겨 적어.
            - 휴대폰이 읽은 글은 참고만 하고, 사진과 다르면 반드시 사진을 따라.
            - 맞춤법이 틀려 보여도 책에 그렇게 인쇄되어 있으면 그대로 둬.
            - 큰따옴표(“ ”)와 문장부호는 사진에 있는 대로.
            - 그림 속 글자, 사진 가장자리에 잘려 보이는 옆 페이지 글, 쪽 번호는 본문에서 빼.
            - 줄 바꿈 때문에 끊긴 낱말은 이어 붙이고, 문단이 바뀌는 곳만 줄을 바꿔.
            - 인쇄된 쪽 번호가 보이면 숫자만 page에, 안 보이면 빈 문자열.

            설명 없이 JSON 한 개로만 답해: {"page":"", "text":"..."}

            휴대폰이 읽은 글:
            $phoneText
        """.trimIndent()

        val content = JSONArray()
            .put(JSONObject().put("type", "image").put("source",
                JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", img)))
            .put(JSONObject().put("type", "text").put("text", prompt))

        var last: VerifyError? = null
        for (model in MODELS) {
            try {
                val reply = ask(apiKey, model, content)
                return parse(reply)
            } catch (e: ModelMissing) {
                continue
            } catch (e: VerifyError) {
                last = e; break
            }
        }
        throw last ?: VerifyError("사용할 수 있는 Claude 모델을 찾지 못했어요.")
    }

    private fun encode(bmp: Bitmap): String {
        val s = minOf(1.0f, 1568f / maxOf(bmp.width, bmp.height))
        val b = if (s < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * s).toInt(), (bmp.height * s).toInt(), true) else bmp
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 88, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun parse(reply: String): Checked {
        val start = reply.indexOf('{')
        val end = reply.lastIndexOf('}')
        if (start >= 0 && end > start) {
            try {
                val o = JSONObject(reply.substring(start, end + 1))
                val text = o.optString("text").trim()
                val page = o.optString("page").filter { it.isDigit() }
                if (text.isNotEmpty()) return Checked(text, if (page.isNotEmpty()) "${page}쪽" else "")
            } catch (_: Exception) {}
        }
        throw VerifyError("Claude의 확인 결과를 읽지 못했어요.")
    }

    private fun ask(apiKey: String, model: String, content: JSONArray): String {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 4096)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 15000
        c.readTimeout = 120000
        c.setRequestProperty("content-type", "application/json")
        c.setRequestProperty("x-api-key", apiKey)
        c.setRequestProperty("anthropic-version", "2023-06-01")
        try {
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
            if (code !in 200..299) {
                val msg = try { JSONObject(text).optJSONObject("error")?.optString("message").orEmpty() } catch (_: Exception) { "" }
                when {
                    code == 404 -> throw ModelMissing()
                    code == 401 -> throw VerifyError("API 키가 맞지 않아요.")
                    msg.contains("credit", true) -> throw VerifyError("API 크레딧(잔액)이 부족해요.")
                    code == 429 || code == 529 -> throw VerifyError("Claude가 지금 바빠요.")
                    else -> throw VerifyError("확인하지 못했어요 ($code)")
                }
            }
            val arr = JSONObject(text).getJSONArray("content")
            val sb = StringBuilder()
            for (i in 0 until arr.length()) sb.append(arr.getJSONObject(i).optString("text"))
            return sb.toString()
        } catch (e: VerifyError) { throw e
        } catch (e: ModelMissing) { throw e
        } catch (e: java.io.IOException) { throw VerifyError("인터넷에 연결되지 않았어요.")
        } catch (e: Exception) { throw VerifyError("확인하지 못했어요 (${e.javaClass.simpleName})")
        } finally { c.disconnect() }
    }
}
