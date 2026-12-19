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
    DOT("Blue dot"), SEDAN("Sedan"), HATCH("Hatchback"), SUV("SUV"), MPV("MPV"), PICKUP("Pickup"), MOTORCYCLE("Motorcycle");
    companion object {
        fun of(k: String?) = entries.firstOrNull { it.name == k } ?: SEDAN
        /** Shapes offered for cars (the motorcycle comes with motorcycle mode). */
        val cars get() = entries.filter { it != MOTORCYCLE }
    }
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
        if (shape == CarShape.MOTORCYCLE) return motorcycle(colour, density)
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
            CarShape.DOT, CarShape.MOTORCYCLE -> listOf(15f, 24f, 45f, 51f)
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

    /** A rider on a motorcycle seen from above (front up): tyres, tank in the chosen colour, seat, rider and helmet. */
    private fun motorcycle(colour: Int, density: Float): Bitmap {
        val d = density
        val bmp = Bitmap.createBitmap((46 * d).toInt(), (76 * d).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val ox = 6 * d; val oy = 6 * d
        fun r(l: Float, t: Float, rr: Float, b: Float) = RectF(ox + l * d, oy + t * d, ox + rr * d, oy + b * d)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val light = blend(colour, Color.WHITE, 0.30f); val dark = blend(colour, Color.BLACK, 0.30f)

        // Shadow
        p.color = Color.argb(70, 0, 0, 0)
        c.drawRoundRect(r(9.5f, 3f, 25.5f, 64.5f), 7 * d, 7 * d, p)
        // Tyres
        p.color = Color.parseColor("#1B1E22")
        c.drawRoundRect(r(14f, 1f, 20f, 15f), 3 * d, 3 * d, p)
        c.drawRoundRect(r(13.5f, 47f, 20.5f, 63f), 3.5f * d, 3.5f * d, p)
        // Front mudguard and headlight
        p.color = colour
        c.drawRoundRect(r(13.5f, 4f, 20.5f, 12f), 3 * d, 3 * d, p)
        p.color = Color.parseColor("#FFF6D0")
        c.drawOval(r(14.5f, 9.5f, 19.5f, 13.5f), p)
        // Handlebar with grips and mirrors
        p.color = Color.parseColor("#3A4048")
        c.drawRoundRect(r(4f, 15f, 30f, 17f), d, d, p)
        p.color = Color.parseColor("#1B1E22")
        c.drawRoundRect(r(3f, 14.5f, 7f, 17.5f), d, d, p); c.drawRoundRect(r(27f, 14.5f, 31f, 17.5f), d, d, p)
        p.color = Color.parseColor("#9AA3AD")
        c.drawOval(r(2f, 11f, 6f, 14f), p); c.drawOval(r(28f, 11f, 32f, 14f), p)
        // Body / tank, shaded across so it reads as 3D
        p.shader = LinearGradient(ox + 9 * d, 0f, ox + 25 * d, 0f, intArrayOf(dark, light, colour, dark), floatArrayOf(0f, 0.35f, 0.65f, 1f), Shader.TileMode.CLAMP)
        c.drawRoundRect(r(10f, 16f, 24f, 52f), 6 * d, 6 * d, p)
        p.shader = null
        p.style = Paint.Style.STROKE; p.strokeWidth = 1.1f * d; p.color = blend(colour, Color.BLACK, 0.45f)
        c.drawRoundRect(r(10f, 16f, 24f, 52f), 6 * d, 6 * d, p)
        p.style = Paint.Style.FILL
        // Seat
        p.color = Color.parseColor("#26292E")
        c.drawRoundRect(r(12f, 36f, 22f, 52f), 4 * d, 4 * d, p)
        // Rider: arms to the grips, shoulders, helmet with visor
        p.color = Color.parseColor("#2F3A4A")
        p.strokeWidth = 3.2f * d; p.strokeCap = Paint.Cap.ROUND; p.style = Paint.Style.STROKE
        c.drawLine(ox + 9.5f * d, oy + 29f * d, ox + 5.5f * d, oy + 17f * d, p)
        c.drawLine(ox + 24.5f * d, oy + 29f * d, ox + 28.5f * d, oy + 17f * d, p)
        p.style = Paint.Style.FILL
        c.drawRoundRect(r(7.5f, 27f, 26.5f, 39f), 6 * d, 6 * d, p)
        p.color = Color.parseColor("#ECEFF3")
        c.drawCircle(ox + 17 * d, oy + 30 * d, 6.2f * d, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 0.9f * d; p.color = Color.parseColor("#7D8790")
        c.drawCircle(ox + 17 * d, oy + 30 * d, 6.2f * d, p)
        p.style = Paint.Style.FILL
        p.color = Color.parseColor("#22313F")
        c.drawArc(r(11.6f, 24.6f, 22.4f, 35.4f), 200f, 140f, false, p)
        // Tail light
        p.color = Color.parseColor("#E53935")
        c.drawRoundRect(r(14f, 52f, 20f, 54f), d, d, p)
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
