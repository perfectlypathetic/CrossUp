package com.example.crossup.game

/**
 * Kullanıcı veya ekran durumu kaynaklı beklenen analiz kesintilerinin neden kodları.
 * Gerçek program hatası (ERROR + stack trace) yerine uyarı (WARN + reason=...) olarak loglanır.
 */
enum class BoardReadReason {
    GRID_NOT_FOUND,
    GRID_PARTIAL,
    RACK_EMPTY,
    RACK_ON_BOARD,
    OPP_PLAYING
}

class BoardReadException(
    val reason: BoardReadReason,
    message: String
) : IllegalStateException(message)
