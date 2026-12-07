package com.example.crossup.ai

import android.content.Context

/**
 * Android `assets/icon_prototypes.json` dosyasından [IconClassifier] yükleyici yardımcısı.
 */
object AndroidIconClassifier {
    fun fromAssets(ctx: Context, embedder: ExternalIconEmbedder? = null): IconClassifier {
        val stream = runCatching { ctx.assets.open("icon_prototypes.json") }.getOrNull()
        return if (stream != null) IconClassifier.fromStream(stream, embedder) else IconClassifier.empty(embedder)
    }
}
