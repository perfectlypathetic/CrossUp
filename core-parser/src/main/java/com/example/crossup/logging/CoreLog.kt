package com.example.crossup.logging

import java.util.Locale

/**
 * Saf JVM çekirdek modüllerinin (`:core-parser`, `:core-game`, `:core-ai`) Android `GameLog`a
 * bağımlılık almadan log ve olay yayabilmesi için hafif arayüz.
 */
interface CoreLogSink {
    fun d(tag: String, msg: String)
    fun i(tag: String, msg: String)
    fun w(tag: String, msg: String)
    fun e(tag: String, msg: String, t: Throwable? = null)
    fun event(type: String, fields: Map<String, Any?> = emptyMap())
}

/**
 * Çekirdek modüller için global log köprüsü.
 * Birim testlerinde `sink == null` olduğunda sessiz no-op olarak çalışır; `:app` başlangıcında `GameLog`'a bağlanır.
 */
object CoreLog {
    @Volatile
    var sink: CoreLogSink? = null

    fun d(tag: String, msg: String) {
        sink?.d(tag, msg)
    }

    fun i(tag: String, msg: String) {
        sink?.i(tag, msg)
    }

    fun w(tag: String, msg: String) {
        sink?.w(tag, msg)
    }

    fun e(tag: String, msg: String, t: Throwable? = null) {
        sink?.e(tag, msg, t)
    }

    fun event(type: String, fields: Map<String, Any?> = emptyMap()) {
        sink?.event(type, fields)
    }

    /** Ondalık sayıyı noktalı biçimde biçimlendirir (yerel ayar bağımsız). */
    fun f(d: Double, n: Int = 2): String =
        runCatching { String.format(Locale.US, "%." + n + "f", d) }.getOrElse { d.toString() }
}
