package com.touchhub

import android.os.SystemClock
import android.view.MotionEvent
import java.util.LinkedHashMap

class RemoteInputService : IRemoteInputService.Stub() {
    private data class Pointer(val id: Int, var x: Float, var y: Float)

    private val pointers = LinkedHashMap<Int, Pointer>()
    private var nextPointerId = 0
    private var downTime = 0L
    private var inputManager: Any? = null
    private var injectMethod: java.lang.reflect.Method? = null

    init {
        try {
            val inputManagerClass = Class.forName("android.hardware.input.InputManager")
            inputManager = inputManagerClass.getMethod("getInstance").invoke(null)
            injectMethod = inputManagerClass.getMethod(
                "injectInputEvent",
                android.view.InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
        } catch (_: Exception) {
            inputManager = null
        }
    }

    override fun tap(x: Float, y: Float) {
        val key = -1
        press(key, x, y)
        release(key)
    }

    override fun press(key: Int, x: Float, y: Float) {
        if (pointers.isEmpty()) downTime = SystemClock.uptimeMillis()
        if (pointers.containsKey(key)) {
            pointers[key]!!.x = x
            pointers[key]!!.y = y
            inject(MotionEvent.ACTION_MOVE)
            return
        }
        pointers[key] = Pointer(nextPointerId++, x, y)
        inject(if (pointers.size == 1) MotionEvent.ACTION_DOWN else {
            MotionEvent.ACTION_POINTER_DOWN or
                (pointerIndex(key) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        })
    }

    override fun move(key: Int, x: Float, y: Float) {
        val pointer = pointers[key] ?: return
        pointer.x = x
        pointer.y = y
        inject(MotionEvent.ACTION_MOVE)
    }

    override fun release(key: Int) {
        val pointer = pointers[key] ?: return
        val index = pointerIndex(key)
        if (pointers.size == 1) {
            inject(MotionEvent.ACTION_UP)
        } else {
            inject(
                MotionEvent.ACTION_POINTER_UP or
                    (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            )
        }
        pointers.remove(key)
    }

    override fun releaseAll() {
        if (pointers.isEmpty()) return
        val keys = pointers.keys.toList()
        for (key in keys) {
            if (pointers.size == 1) {
                inject(MotionEvent.ACTION_UP)
            } else {
                val index = pointerIndex(key)
                inject(
                    MotionEvent.ACTION_POINTER_UP or
                        (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                )
            }
            pointers.remove(key)
        }
        pointers.clear()
    }

    override fun destroy() {
        releaseAll()
    }

    private fun pointerIndex(key: Int): Int =
        pointers.keys.indexOf(key)

    private fun inject(action: Int) {
        val manager = inputManager ?: return
        val method = injectMethod ?: return
        if (pointers.isEmpty() && action == MotionEvent.ACTION_UP) {
            return
        }

        val values = pointers.values.toList()
        val properties = Array(values.size) {
            MotionEvent.PointerProperties().apply {
                id = values[it].id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coordinates = Array(values.size) {
            MotionEvent.PointerCoords().apply {
                x = values[it].x
                y = values[it].y
                pressure = 1f
                size = 1f
            }
        }

        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(
            downTime,
            now,
            action,
            values.size,
            properties,
            coordinates,
            0,
            0,
            1f,
            1f,
            0,
            0,
            0,
            0
        )
        try {
            method.invoke(manager, event, 2)
        } catch (_: Exception) {
        } finally {
            event.recycle()
        }
    }
}
