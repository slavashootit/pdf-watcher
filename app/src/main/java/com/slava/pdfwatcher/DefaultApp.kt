package com.slava.pdfwatcher

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.File

/**
 * Who opens PDFs on this phone, and the shortest way to become that app. Android has no "make me the default"
 * request for files, only the "Open with" sheet, so we show it on a tiny document of our own.
 */
object DefaultApp {
    private const val PREFS = "settings"
    private const val CLOSED = "default_card_closed"
    const val SAMPLE = "sample"

    /** [label] is the app that opens PDFs now; null when the phone asks every time. */
    class State(val ours: Boolean, val label: String?, val pkg: String?)

    fun state(ctx: Context): State {
        val pm = ctx.packageManager
        val a = pm.resolveActivity(viewIntent(), PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        // The "Open with" sheet itself belongs to the system: it answers when nothing is chosen yet.
        val sheet = a == null || a.packageName == "android" || a.name.contains("Resolver")
        return State(
            ours = a?.packageName == ctx.packageName,
            label = if (sheet) null else a!!.loadLabel(pm).toString(),
            pkg = if (sheet) null else a!!.packageName,
        )
    }

    fun isClosed(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(CLOSED, false)

    fun close(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(CLOSED, true).apply()

    /** Shows the "Open with" sheet, or, when another app is already chosen, the screen where that is undone. */
    fun choose(act: Activity) {
        val other = state(act).pkg?.takeIf { it != act.packageName }
        if (other != null) {
            val app = Uri.parse("package:$other")
            val tries = listOfNotNull(
                if (Build.VERSION.SDK_INT >= 31) Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, app) else null,
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app),
            )
            tries.any { runCatching { act.startActivity(it) }.isSuccess }
            return
        }
        File(act.cacheDir, "sample").deleteRecursively()  // written anew, in case an update changed the text
        sample(act)
        act.startActivity(viewIntent().addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun viewIntent() = Intent(Intent.ACTION_VIEW)
        .setDataAndType(ShareProvider.uriFor(SAMPLE, "PDF Watcher.pdf"), "application/pdf")

    fun isSample(uri: Uri?) = uri != null && uri.authority == ShareProvider.AUTH && uri.pathSegments.firstOrNull() == SAMPLE

    /** One small page that says what has just happened, whichever app shows it. */
    fun sample(ctx: Context): File {
        val f = File(ctx.cacheDir, "sample/page.pdf")
        if (f.length() > 0) return f
        f.parentFile?.mkdirs()
        val doc = PdfDocument()
        try {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(360, 480, 1).create())
            fun put(s: String, size: Float, color: Int, bold: Boolean, y: Float): Float {
                val p = TextPaint().apply {
                    isAntiAlias = true
                    textSize = size
                    this.color = color
                    typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
                }
                val l = StaticLayout.Builder.obtain(s, 0, s.length, p, 296).setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, 1.2f).build()
                page.canvas.save()
                page.canvas.translate(32f, y)
                l.draw(page.canvas)
                page.canvas.restore()
                return y + l.height
            }
            var y = put("Майже готово", 30f, Color.rgb(22, 22, 26), true, 56f)
            y = put(
                "Якщо ти бачиш цю сторінку в PDF Watcher і у вікні вибору натиснуто «Завжди», усе зроблено: " +
                    "відтепер кожен PDF відкриватиметься тут.",
                16f, Color.rgb(60, 60, 68), false, y + 14f,
            )
            put(
                "Якщо натиснуто «Лише цього разу», повернись назад і торкнись «Зробити головним» ще раз.",
                16f, Color.rgb(60, 60, 68), false, y + 14f,
            )
            doc.finishPage(page)
            f.outputStream().use { doc.writeTo(it) }
        } finally {
            doc.close()
        }
        return f
    }
}
