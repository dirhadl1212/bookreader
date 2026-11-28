package com.pungcha.bookreader

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 앱을 켤 때 GitHub에 올라온 최신 버전을 확인하고,
 * 더 새로운 버전이 있으면 "업데이트" 버튼 하나로 받아서 설치 화면을 띄운다.
 * (안드로이드 규칙상 마지막 '설치' 버튼은 사람이 직접 눌러야 한다)
 */
object Updater {
    private const val REPO = "dirhadl1212/bookreader"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var checkedThisRun = false

    data class Release(val code: Long, val name: String, val notes: String, val apkUrl: String)

    fun currentCode(a: Activity): Long =
        a.packageManager.getPackageInfo(a.packageName, 0).longVersionCode

    fun currentName(a: Activity): String =
        a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: ""

    /** 앱 시작 때 한 번, 조용히 확인 (인터넷이 없으면 아무 일도 없음) */
    fun checkOnStart(a: Activity) {
        if (checkedThisRun) return
        checkedThisRun = true
        check(a, silent = true)
    }

    fun check(a: Activity, silent: Boolean) {
        io.execute {
            val r = try { latest() } catch (e: Exception) { null }
            main.post {
                if (a.isFinishing) return@post
                if (r != null && r.code > currentCode(a)) offer(a, r)
                else if (!silent) Toast.makeText(a, if (r == null) "업데이트를 확인하지 못했어요 (인터넷 확인)" else "지금이 최신 버전이에요", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun latest(): Release? {
        val c = URL(API).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        try {
            if (c.responseCode != 200) return null
            val o = JSONObject(c.inputStream.bufferedReader().readText())
            val tag = o.optString("tag_name") // 예: v102
            val code = tag.trimStart('v', 'V').toLongOrNull() ?: return null
            val assets = o.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) {
                    return Release(code, o.optString("name", tag), o.optString("body"), a.getString("browser_download_url"))
                }
            }
            return null
        } finally { c.disconnect() }
    }

    private fun offer(a: Activity, r: Release) {
        AlertDialog.Builder(a)
            .setTitle("새 버전이 있어요 🎉")
            .setMessage("${r.name}\n\n${r.notes.take(400)}\n\n지금 업데이트할까요? 찍어 둔 페이지는 그대로 남아요.")
            .setPositiveButton("업데이트") { _, _ -> download(a, r) }
            .setNegativeButton("나중에", null)
            .show()
    }

    private fun download(a: Activity, r: Release) {
        if (!a.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(a)
                .setMessage("처음 한 번만, 이 앱이 업데이트를 설치할 수 있게 허용해 주세요.\n다음 화면에서 ‘이 출처 허용’을 켜고 돌아와서 업데이트를 다시 눌러 주세요.")
                .setPositiveButton("허용하러 가기") { _, _ ->
                    a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}")))
                    checkedThisRun = false
                }
                .setNegativeButton("취소", null).show()
            return
        }
        val bar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; setPadding(48, 24, 48, 24)
        }
        val dlg = AlertDialog.Builder(a).setTitle("새 버전 받는 중…").setView(bar).setCancelable(false).show()
        io.execute {
            val dir = File(a.getExternalFilesDir(null), "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val out = File(dir, "bookreader-${r.code}.apk")
            val ok = try {
                val c = URL(r.apkUrl).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = true
                c.connectTimeout = 15000; c.readTimeout = 30000
                val total = c.contentLengthLong
                c.inputStream.use { input ->
                    out.outputStream().use { o ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            done += n
                            if (total > 0) { val p = (done * 100 / total).toInt(); main.post { bar.progress = p } }
                        }
                    }
                }
                c.disconnect()
                true
            } catch (e: Exception) { false }
            main.post {
                dlg.dismiss()
                if (!ok) {
                    Toast.makeText(a, "받다가 끊겼어요. 잠시 뒤 다시 해 주세요.", Toast.LENGTH_LONG).show()
                    return@post
                }
                val uri = FileProvider.getUriForFile(a, "${a.packageName}.files", out)
                a.startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }
}
