package com.example.crossup.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import com.example.crossup.service.CaptureService

/**
 * Başlatma sırasında ekran filtresi / Twilight tespiti için sabit renkli referans şerit.
 * Bitmap ile çizildiği ve force-dark kapatıldığı için OEM koyu tema müdahalesinden etkilenmez.
 * Sol yarı: saf beyaz (#FFFFFF), sağ yarı: referans mavi (#2196F3).
 */
class CalibrationBarView(ctx: Context) : View(ctx) {
    private val bmp = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888).apply {
        setPixel(0, 0, Color.WHITE)
        setPixel(1, 0, CaptureService.CAL_BLUE)
    }
    private val paint = Paint().apply {
        isFilterBitmap = false
        isDither = false
    }
    private val srcLeft = Rect(0, 0, 1, 1)
    private val srcRight = Rect(1, 0, 2, 1)
    private val dstLeft = Rect()
    private val dstRight = Rect()

    init {
        isForceDarkAllowed = false
    }

    override fun onDraw(canvas: Canvas) {
        val mid = width / 2
        dstLeft.set(0, 0, mid, height)
        dstRight.set(mid, 0, width, height)
        canvas.drawBitmap(bmp, srcLeft, dstLeft, paint)
        canvas.drawBitmap(bmp, srcRight, dstRight, paint)
    }
}
