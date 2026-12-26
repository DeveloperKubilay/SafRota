package com.safrota.app

import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.File

/** Kullanıcının sorun bildirmesi: metin telefonda hazırlanır, kime gideceğini kişi seçer. Konum ve adres eklenmez. */
object Report {
    private fun file(c: Context) = File(c.filesDir, "son_cokme.txt")

    /** Uygulama çökerse nedeni telefonda saklanır; kendiliğinden hiçbir yere gönderilmez. */
    fun watch(context: Context) {
        val app = context.applicationContext
        val before = Thread.getDefaultUncaughtExceptionHandler()
        if (before is Watcher) return
        Thread.setDefaultUncaughtExceptionHandler(Watcher(app, before))
    }

    private class Watcher(val app: Context, val before: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            runCatching { file(app).writeText(trace(e)) }
            before?.uncaughtException(t, e)
        }
    }

    /** Hata iletisi aranan yeri ya da konumu taşıyabilir; yalnız hata türü ve kod satırları alınır. */
    fun trace(e: Throwable): String = generateSequence(e) { it.cause }.take(4).joinToString("\n") { x ->
        x.javaClass.name + "\n" + x.stackTrace.take(12).joinToString("\n") { "  $it" }
    }

    fun text(version: String, phone: String, android: String, city: String?, crash: String?) = buildString {
        append("SafRota sorun bildirimi\n\nNe oldu? (buraya yaz)\n\n\nHangi hat ya da durakta, saat kaçta?\n\n\n")
        append("Sürüm: $version, telefon: $phone, Android $android" + (city?.let { ", şehir: $it" } ?: ""))
        if (crash != null) append("\n\nSon çökme:\n$crash")
    }

    fun send(context: Context, city: String?) {
        val f = file(context)
        val crash = runCatching { f.takeIf { it.exists() }?.readText()?.take(4000) }.getOrNull()
        val body = text(BuildConfig.VERSION_NAME, "${Build.MANUFACTURER} ${Build.MODEL}", Build.VERSION.RELEASE, city, crash)
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "SafRota sorun bildirimi").putExtra(Intent.EXTRA_TEXT, body), "Kime göndereceksin?"))
    }
}
