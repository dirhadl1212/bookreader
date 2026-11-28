package com.pungcha.bookreader

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 페이지 글(사진은 보내지 않음)을 Claude에게 보내 이야기 흐름에 맞는 순서를 받아온다.
 * 반드시 백그라운드 스레드에서 호출할 것.
 */
object Orderer {
    private const val URL_MESSAGES = "https://api.anthropic.com/v1/messages"
    // 순서 맞추기는 간단한 일이라 빠르고 저렴한 모델을 먼저 쓴다
    private val MODELS = listOf("claude-haiku-5-5", "claude-sonnet-5-5")

    class OrderError(msg: String) : Exception(msg)

    /** 이야기 순서대로 정렬된 페이지 id 목록을 돌려준다 */
    fun order(apiKey: String, pages: List<Page>): List<String> {
        val ids = pages.map { it.id }
        val list = JSONArray()
        pages.forEach { p ->
            list.put(JSONObject().put("id", p.id).put("쪽번호", p.page).put("글", p.text.take(900)))
        }
        val prompt = """
            다음은 어린이 그림책의 페이지들을 사진으로 찍어 글자를 읽은 것이야. 글자 인식이 조금 틀렸을 수 있어.
            페이지 순서는 뒤섞여 있어. 이야기 흐름(일어난 일의 순서, 앞 페이지 끝 문장이 다음 페이지로 이어지는 곳,
            따옴표가 열리고 닫히는 곳, 보이는 쪽 번호)을 보고 책의 원래 순서를 정해 줘.
            작품 해설이나 '이 책이 전하는 이야기' 같은 페이지는 맨 뒤에 둬.
            설명 없이, 모든 id를 한 번씩만 써서 아래 모양의 JSON 한 줄로만 답해:
            {"order":["id", "id", ...]}

            페이지들:
            $list
        """.trimIndent()

        var last: OrderError? = null
        for (model in MODELS) {
            try {
                val reply = ask(apiKey, model, prompt)
                val found = pickIds(reply, ids)
                if (found.size < (ids.size + 1) / 2) throw OrderError("Claude의 답에서 순서를 찾지 못했어요. 다시 눌러 주세요.")
                return complete(found, pages)
            } catch (e: ModelMissing) {
                continue
            } catch (e: OrderError) {
                last = e; break
            }
        }
        throw last ?: OrderError("사용할 수 있는 Claude 모델을 찾지 못했어요.")
    }

    private class ModelMissing : Exception()

    /**
     * 답에서 순서를 뽑는다. Claude가 앞뒤에 설명을 붙이거나 모양이 조금 달라도 되도록,
     * "order" 목록이 있으면 그 안에서, 없으면 답 전체에서 페이지 id가 나온 순서대로 고른다.
     */
    private fun pickIds(reply: String, ids: List<String>): List<String> {
        val area = Regex("\"order\"\\s*:\\s*\\[([\\s\\S]*?)\\]").find(reply)?.groupValues?.get(1) ?: reply
        val hits = ids.mapNotNull { id -> area.indexOf(id).takeIf { it >= 0 }?.let { it to id } }
        return hits.sortedBy { it.first }.map { it.second }
    }

    private fun ask(apiKey: String, model: String, prompt: String): String {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 2048)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
        val c = URL(URL_MESSAGES).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 15000
        c.readTimeout = 90000
        c.setRequestProperty("content-type", "application/json")
        c.setRequestProperty("x-api-key", apiKey)
        c.setRequestProperty("anthropic-version", "2023-06-01")
        try {
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (code !in 200..299) {
                val msg = try { JSONObject(text).optJSONObject("error")?.optString("message").orEmpty() } catch (_: Exception) { "" }
                when {
                    code == 404 || msg.contains("model", true) && code == 400 && msg.contains("not", true) -> throw ModelMissing()
                    code == 401 -> throw OrderError("API 키가 맞지 않아요. 키를 다시 확인해 주세요.")
                    msg.contains("credit", true) -> throw OrderError("API 크레딧(잔액)이 부족해요. console.anthropic.com에서 충전해 주세요.")
                    code == 429 || code == 529 -> throw OrderError("Claude가 지금 바빠요. 잠시 뒤 다시 눌러 주세요.")
                    else -> throw OrderError("순서를 정하지 못했어요 ($code)")
                }
            }
            val reply = JSONObject(text).getJSONArray("content")
            val sb = StringBuilder()
            for (i in 0 until reply.length()) sb.append(reply.getJSONObject(i).optString("text"))
            return sb.toString()
        } catch (e: OrderError) {
            throw e
        } catch (e: ModelMissing) {
            throw e
        } catch (e: java.io.IOException) {
            throw OrderError("인터넷에 연결되지 않았어요.")
        } catch (e: Exception) {
            throw OrderError("Claude의 답을 읽지 못했어요. 다시 눌러 주세요. (${e.javaClass.simpleName}: ${e.message?.take(60)})")
        } finally {
            c.disconnect()
        }
    }

    /** 빠지거나 겹친 id가 있어도 모든 페이지가 한 번씩 들어가게 정리 */
    private fun complete(ids: List<String>, pages: List<Page>): List<String> {
        val known = pages.map { it.id }.toSet()
        val out = LinkedHashSet<String>()
        ids.forEach { if (it in known) out.add(it) }
        pages.forEach { out.add(it.id) }
        return out.toList()
    }
}
