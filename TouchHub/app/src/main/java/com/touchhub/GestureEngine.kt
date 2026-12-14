package com.touchhub

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Convierte los toques de los controles en gestos inyectados con dispatchGesture().
 *
 * Todos los contactos activos viajan juntos en UN solo gesto por ciclo; los trazos que siguen
 * apoyados se continúan con continueStroke(). Regla de seguridad: si Android cancela o rechaza
 * un gesto, TODOS los contactos se olvidan (nunca se reaplican solos), para que no quede un
 * "dedo fantasma" apoyado que bloquee los toques reales.
 */
class GestureEngine(private val service: AccessibilityService) {

    companion object {
        private const val TICK_MS = 50L
        private const val MAX_HOLD_MS = 2000L // límite de seguridad por toque apoyado
    }

    private class Contact(var x: Float, var y: Float, val limited: Boolean) {
        var lastX = x
        var lastY = y
        var stroke: GestureDescription.StrokeDescription? = null
        var releasing = false
        var oneShot = false
        var since = SystemClock.uptimeMillis()
    }

    /** Se llama cuando Android cancela o rechaza un gesto y se olvidan todos los contactos. */
    var onLost: (() -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val contacts = LinkedHashMap<Int, Contact>()
    private var inFlight = false
    private var destroyed = false

    private val callback = object : AccessibilityService.GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            inFlight = false
            pump()
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            inFlight = false
            contacts.clear()
            onLost?.invoke()
        }
    }

    fun isActive(key: Int): Boolean {
        val c = contacts[key] ?: return false
        return !c.releasing
    }

    /** Toque corto (50 ms) en x,y. Sin reintentos. */
    fun tap(key: Int, x: Float, y: Float) {
        val c = Contact(x, y, true)
        c.oneShot = true
        contacts[key] = c
        pump()
    }

    /** Apoya un dedo en x,y y lo mantiene hasta release(). limited=false quita el límite de tiempo. */
    fun press(key: Int, x: Float, y: Float, limited: Boolean = true) {
        val c = contacts[key]
        if (c != null && !c.oneShot) {
            c.releasing = false
            c.x = x
            c.y = y
            c.since = SystemClock.uptimeMillis()
        } else {
            contacts[key] = Contact(x, y, limited)
        }
        pump()
    }

    /** Mueve el dedo apoyado (se aplica en el próximo ciclo). */
    fun move(key: Int, x: Float, y: Float) {
        val c = contacts[key] ?: return
        if (c.releasing) return
        c.x = x
        c.y = y
    }

    fun release(key: Int) {
        val c = contacts[key] ?: return
        c.releasing = true
        pump()
    }

    /** Olvida el contacto sin enviar nada (el sistema ya lo canceló al tocar el dedo real). */
    fun drop(key: Int) {
        contacts.remove(key)
    }

    fun releaseAll() {
        for (c in contacts.values) c.releasing = true
        pump()
    }

    fun destroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        contacts.clear()
    }

    private fun pump() {
        if (destroyed || inFlight || contacts.isEmpty()) return

        val now = SystemClock.uptimeMillis()
        val builder = GestureDescription.Builder()
        val maxStrokes = GestureDescription.getMaxStrokeCount()
        var count = 0
        val finished = mutableListOf<Int>()

        for ((key, c) in contacts) {
            if (count >= maxStrokes) break
            if (!c.oneShot && !c.releasing && c.limited && now - c.since > MAX_HOLD_MS) {
                c.releasing = true
            }
            val path = Path()
            val prev = c.stroke
            val sd: GestureDescription.StrokeDescription

            if (c.oneShot) {
                path.moveTo(c.x, c.y)
                sd = GestureDescription.StrokeDescription(path, 0, TICK_MS, false)
                finished.add(key)
            } else if (prev == null) {
                path.moveTo(c.lastX, c.lastY)
                if (c.x != c.lastX || c.y != c.lastY) path.lineTo(c.x, c.y)
                sd = GestureDescription.StrokeDescription(path, 0, TICK_MS, !c.releasing)
                if (c.releasing) finished.add(key)
            } else {
                path.moveTo(c.lastX, c.lastY)
                if (c.x != c.lastX || c.y != c.lastY) path.lineTo(c.x, c.y)
                sd = prev.continueStroke(path, 0, TICK_MS, !c.releasing)
                if (c.releasing) finished.add(key)
            }

            builder.addStroke(sd)
            c.stroke = sd
            c.lastX = c.x
            c.lastY = c.y
            count++
        }

        if (count == 0) return
        for (k in finished) contacts.remove(k)

        val ok = try {
            service.dispatchGesture(builder.build(), callback, handler)
        } catch (e: Exception) {
            false
        }

        if (ok) {
            inFlight = true
        } else {
            contacts.clear()
            onLost?.invoke()
        }
    }
}
