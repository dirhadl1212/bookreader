package com.pungcha.bookreader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions

/**
 * 사진 속 글자를 휴대폰 안에서 읽는다(구글 ML Kit 한국어, 인터넷 필요 없음).
 * 책을 옆으로 눕혀 찍은 사진도 읽을 수 있게 여러 방향으로 돌려 보고 가장 잘 읽힌 결과를 쓴다.
 * 반드시 백그라운드 스레드에서 호출할 것.
 */
object Ocr {
    data class Result(val text: String, val page: String, val bitmap: Bitmap)

    private val recognizer by lazy {
        TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    }

    fun read(ctx: Context, uri: Uri): Result {
        val bmp = loadBitmap(ctx, uri)
        var best: Text? = null
        var bestScore = -1
        var bestRot = 0
        for (rot in intArrayOf(0, 90, 270, 180)) {
            val r = Tasks.await(recognizer.process(InputImage.fromBitmap(bmp, rot)))
            val score = hangul(r.text)
            if (score > bestScore) {
                best = r; bestScore = score; bestRot = rot
            }
            if (score >= 60) break
        }
        val (text, page) = clean(best)
        val upright = if (bestRot == 0) bmp else rotate(bmp, bestRot)
        return Result(text, page, upright)
    }

    private fun loadBitmap(ctx: Context, uri: Uri): Bitmap {
        val src = ImageDecoder.createSource(ctx.contentResolver, uri)
        // ImageDecoder는 사진의 회전 정보(EXIF)를 자동으로 반영한다
        return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val m = maxOf(w, h)
            if (m > 2400) {
                val s = 2400.0 / m
                decoder.setTargetSize((w * s).toInt(), (h * s).toInt())
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }

    private fun rotate(bmp: Bitmap, deg: Int): Bitmap {
        val m = android.graphics.Matrix().apply { postRotate(deg.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    private fun hangul(s: String): Int = s.count { it in '가'..'힣' }

    /** 쪽 번호를 따로 빼고, 그림 속 짧은 글자 조각은 버리고, 줄을 이어 붙인다 */
    private fun clean(t: Text?): Pair<String, String> {
        if (t == null) return "" to ""
        var page = ""
        val lines = mutableListOf<String>()
        for (block in t.textBlocks) {
            for (line in block.lines) {
                val s = line.text.trim()
                if (s.isEmpty()) continue
                if (Regex("^\\d{1,3}$").matches(s)) {
                    page = "${s}쪽"; continue
                }
                if (hangul(s) == 0 && s.length < 4) continue
                lines.add(s)
            }
        }
        val text = lines.joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .replace(Regex("\\s+([.,!?”’])"), "$1")
            .trim()
        return text to page
    }
}
