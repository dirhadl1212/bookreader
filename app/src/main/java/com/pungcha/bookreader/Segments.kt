package com.pungcha.bookreader

/**
 * 글을 "해설"과 "대사(따옴표 안의 말)"로 나눈다.
 * role 0 = 해설, 1과 2 = 대화하는 두 인물(번갈아 말한다고 보고 목소리를 바꿔 읽는다).
 * 글자는 하나도 바꾸지 않는다. 큰따옴표만 소리 내어 읽지 않도록 뺀다.
 * (작은따옴표는 ‘쾅’ 같은 소리 흉내에 쓰이므로 해설로 그대로 읽는다)
 */
data class Segment(val text: String, val role: Int)

object Segments {
    private const val OPEN = "“\"「『"
    private const val CLOSE = "”\"」』"

    fun split(text: String): List<Segment> {
        val out = mutableListOf<Segment>()
        val sb = StringBuilder()
        var inQuote = false
        var lastRole = 0

        fun flush(quote: Boolean) {
            val t = sb.toString().trim()
            sb.setLength(0)
            if (t.isEmpty()) return
            if (!quote) {
                out.add(Segment(t, 0))
                // 해설이 길게 끼면 대화가 끊긴 것으로 본다
                if (t.length > 60) lastRole = 0
                return
            }
            // 부르는 말로 누가 말하는지 짐작: "주인님"을 부르면 종자, 아니면 번갈아
            val role = when {
                t.contains("주인님") -> 2
                lastRole == 1 -> 2
                else -> 1
            }
            out.add(Segment(t, role))
            lastRole = role
        }

        for (c in text) {
            when {
                !inQuote && OPEN.indexOf(c) >= 0 -> { flush(false); inQuote = true }
                inQuote && CLOSE.indexOf(c) >= 0 -> { flush(true); inQuote = false }
                else -> sb.append(c)
            }
        }
        flush(inQuote)
        return out
    }
}
