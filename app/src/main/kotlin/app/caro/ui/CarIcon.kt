package app.caro.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader

/** Car body shapes for the map icon, seen from above (nose pointing up). */
enum class CarShape(val label: String) {
    DOT("Blue dot"), SEDAN("Sedan"), HATCH("Hatchback"), SUV("SUV"), MPV("MPV"), PICKUP("Pickup");
    companion object { fun of(k: String?) = entries.firstOrNull { it.name == k } ?: SEDAN }
}

/** Paint colours offered in Settings (name to ARGB). */
val CarColours = listOf(
    "White" to 0xFFF4F5F7.toInt(), "Silver" to 0xFFB8BEC6.toInt(), "Grey" to 0xFF5E6670.toInt(), "Black" to 0xFF1E2126.toInt(),
    "Red" to 0xFFD32F2F.toInt(), "Blue" to 0xFF1565F0.toInt(), "Navy" to 0xFF1F3A68.toInt(), "Green" to 0xFF2E7D4F.toInt(),
    "Orange" to 0xFFEF7B1A.toInt(), "Yellow" to 0xFFF2C230.toInt(), "Brown" to 0xFF7A5236.toInt(), "Maroon" to 0xFF7B1E2B.toInt(),
)

/**
 * Draws a top-down car in the chosen colour: shaded body, dark glass, mirrors, lights and a soft shadow.
 * Drawn in code so every colour looks right (no tinting a single-colour icon).
 */
object CarIcon {
    fun bitmap(shape: CarShape, colour: Int, density: Float): Bitmap {
        val w = (34 * density).toInt(); val h = (64 * density).toInt()
        val bmp = Bitmap.createBitmap(w + (12 * density).toInt(), h + (12 * density).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val d = density
        val ox = 6 * d; val oy = 6 * d
        fun r(l: Float, t: Float, rr: Float, b: Float) = RectF(ox + l * d, oy + t * d, ox + rr * d, oy + b * d)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        // Proportions per shape (in a 34 x 64 box): body length, cabin start/end, roof length.
        val (bodyTop, bodyBottom) = when (shape) { CarShape.HATCH -> 6f to 58f; CarShape.SUV, CarShape.MPV, CarShape.PICKUP -> 1f to 63f; else -> 3f to 61f }
        val bodyW = when (shape) { CarShape.SUV, CarShape.PICKUP -> 0f; CarShape.HATCH -> 2f; else -> 1f }

        // Shadow
        p.color = Color.argb(70, 0, 0, 0)
        c.drawRoundRect(r(bodyW - 1.5f, bodyTop + 1.5f, 34 - bodyW + 1.5f, bodyBottom + 2.5f), 9 * d, 9 * d, p)

        // Body with a light-to-dark shade across, so it reads as 3D.
        val light = blend(colour, Color.WHITE, 0.30f); val dark = blend(colour, Color.BLACK, 0.28f)
        p.shader = LinearGradient(ox, 0f, ox + 34 * d, 0f, intArrayOf(dark, light, colour, dark), floatArrayOf(0f, 0.35f, 0.65f, 1f), Shader.TileMode.CLAMP)
        val body = r(bodyW, bodyTop, 34 - bodyW, bodyBottom)
        c.drawRoundRect(body, 10 * d, 10 * d, p)
        p.shader = null
        p.style = Paint.Style.STROKE; p.strokeWidth = 1.2f * d; p.color = blend(colour, Color.BLACK, 0.45f)
        c.drawRoundRect(body, 10 * d, 10 * d, p)
        p.style = Paint.Style.FILL

        // Mirrors
        p.color = dark
        val mirrorY = bodyTop + (if (shape == CarShape.HATCH) 15f else 17f)
        c.drawRoundRect(r(bodyW - 3f, mirrorY, bodyW + 1f, mirrorY + 4f), 1.5f * d, 1.5f * d, p)
        c.drawRoundRect(r(33 - bodyW, mirrorY, 37 - bodyW, mirrorY + 4f), 1.5f * d, 1.5f * d, p)

        val glass = Color.parseColor("#22313F"); val glassHi = Color.parseColor("#4F6B85")
        p.shader = LinearGradient(0f, oy + bodyTop * d, 0f, oy + bodyBottom * d, glassHi, glass, Shader.TileMode.CLAMP)
        // Windscreen (trapezoid), roof, rear window: positions depend on the shape.
        val (wsTop, wsBottom, rwTop, rwBottom) = when (shape) {
            CarShape.SEDAN -> listOf(15f, 24f, 45f, 51f)
            CarShape.HATCH -> listOf(16f, 25f, 49f, 54f)
            CarShape.SUV -> listOf(13f, 21f, 54f, 58f)
            CarShape.MPV -> listOf(11f, 20f, 55f, 59f)
            CarShape.PICKUP -> listOf(13f, 21f, 33f, 36f)
            CarShape.DOT -> listOf(15f, 24f, 45f, 51f)
        }
        val ins = bodyW + 4f
        c.drawPath(trapezoid(r(ins, wsTop, 34 - ins, wsBottom), 3f * d), p)
        c.drawPath(trapezoid(r(ins, rwTop, 34 - ins, rwBottom), -3f * d), p)
        // Side windows
        c.drawRoundRect(r(ins - 1.5f, wsBottom + 1f, ins + 0.8f, rwTop - 1f), d, d, p)
        c.drawRoundRect(r(33.2f - ins, wsBottom + 1f, 35.5f - ins, rwTop - 1f), d, d, p)
        p.shader = null

        // Roof (slightly lighter) and details
        p.color = blend(colour, Color.WHITE, 0.12f)
        c.drawRoundRect(r(ins + 1f, wsBottom + 0.5f, 33 - ins, rwTop - 0.5f), 3 * d, 3 * d, p)
        if (shape == CarShape.SUV || shape == CarShape.MPV) {   // roof rails
            p.color = dark
            c.drawRect(r(ins + 1.5f, wsBottom + 2f, ins + 2.7f, rwTop - 2f), p)
            c.drawRect(r(31.3f - ins, wsBottom + 2f, 32.5f - ins, rwTop - 2f), p)
        }
        if (shape == CarShape.PICKUP) {   // open bed
            p.color = blend(colour, Color.BLACK, 0.4f)
            c.drawRoundRect(r(bodyW + 3f, 38f, 31 - bodyW, 60f), 2 * d, 2 * d, p)
            p.color = blend(colour, Color.BLACK, 0.25f)
            for (y in listOf(44f, 50f, 56f)) c.drawRect(r(bodyW + 4f, y, 30 - bodyW, y + 0.8f), p)
        }

        // Head lights (front, top of icon) and tail lights
        p.color = Color.parseColor("#FFF6D0")
        c.drawRoundRect(r(bodyW + 3f, bodyTop + 1f, bodyW + 9f, bodyTop + 3.2f), d, d, p)
        c.drawRoundRect(r(25 - bodyW, bodyTop + 1f, 31 - bodyW, bodyTop + 3.2f), d, d, p)
        p.color = Color.parseColor("#E53935")
        c.drawRoundRect(r(bodyW + 3f, bodyBottom - 3f, bodyW + 9f, bodyBottom - 1f), d, d, p)
        c.drawRoundRect(r(25 - bodyW, bodyBottom - 3f, 31 - bodyW, bodyBottom - 1f), d, d, p)
        return bmp
    }

    /** A trapezoid inside [b]: [inset] > 0 narrows the top (windscreen), < 0 narrows the bottom (rear window). */
    private fun trapezoid(b: RectF, inset: Float) = Path().apply {
        val top = if (inset > 0) inset else 0f; val bottom = if (inset < 0) -inset else 0f
        moveTo(b.left + top, b.top); lineTo(b.right - top, b.top); lineTo(b.right - bottom, b.bottom); lineTo(b.left + bottom, b.bottom); close()
    }

    private fun blend(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())
}
