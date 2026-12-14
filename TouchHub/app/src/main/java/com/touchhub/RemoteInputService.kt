package com.touchhub

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.RemoteException
import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import java.lang.reflect.InvocationTargetException
import java.util.LinkedHashMap

class RemoteInputService : IRemoteInputService.Stub {
    private data class Pointer(val id: Int, var x: Float, var y: Float)

    private val pointers = LinkedHashMap<Int, Pointer>()
    private var downTime = 0L
    private var inputManager: Any? = null
    private var injectMethod: java.lang.reflect.Method? = null
    private var initializationError: Throwable? = null

    constructor() : super() {
        initialize(null)
    }

    constructor(context: Context) : super() {
        initialize(context)
    }

    private fun initialize(context: Context?) {
        try {
            val globalClass = Class.forName("android.hardware.input.InputManagerGlobal")
            inputManager = globalClass.getMethod("getInstance").invoke(null)
                ?: throw IllegalStateException("InputManagerGlobal is unavailable")
            injectMethod = globalClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
        } catch (globalError: Throwable) {
            try {
                val managerClass = Class.forName("android.hardware.input.InputManager")
                inputManager = context?.getSystemService(InputManager::class.java)
                    ?: managerClass.getMethod("getInstance").invoke(null)
                    ?: throw IllegalStateException("InputManager is unavailable")
                injectMethod = managerClass.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
            } catch (managerError: Throwable) {
                initializationError = managerError
                managerError.addSuppressed(globalError)
            }
        }
    }

    @Synchronized
    override fun isReady(): Boolean = inputManager != null && injectMethod != null

    @Synchronized
    override fun tap(x: Float, y: Float) {
        val key = -1
        press(key, x, y)
        SystemClock.sleep(40)
        release(key)
    }

    @Synchronized
    override fun press(key: Int, x: Float, y: Float) {
        if (pointers.isEmpty()) downTime = SystemClock.uptimeMillis()
        if (pointers.containsKey(key)) {
            pointers[key]!!.x = x
            pointers[key]!!.y = y
            inject(MotionEvent.ACTION_MOVE)
            return
        }
        val usedIds = pointers.values.mapTo(HashSet()) { it.id }
        val pointerId = (0..31).firstOrNull { it !in usedIds }
            ?: throw RemoteException("Maximum simultaneous pointer count reached")
        pointers[key] = Pointer(pointerId, x, y)
        inject(if (pointers.size == 1) MotionEvent.ACTION_DOWN else {
            MotionEvent.ACTION_POINTER_DOWN or
                (pointerIndex(key) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        })
    }

    @Synchronized
    override fun move(key: Int, x: Float, y: Float) {
        val pointer = pointers[key] ?: return
        pointer.x = x
        pointer.y = y
        inject(MotionEvent.ACTION_MOVE)
    }

    @Synchronized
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

    @Synchronized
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

    @Synchronized
    override fun destroy() {
        releaseAll()
    }

    private fun pointerIndex(key: Int): Int =
        pointers.keys.indexOf(key)

    private fun inject(action: Int) {
        val manager = inputManager ?: throw unavailable()
        val method = injectMethod ?: throw unavailable()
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
        val deviceId = InputDevice.getDeviceIds()
            .firstOrNull { InputDevice.getDevice(it)?.supportsSource(InputDevice.SOURCE_TOUCHSCREEN) == true }
            ?: 0
        val event = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MotionEvent.obtain(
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
                deviceId,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
                0
            )
        } else {
            MotionEvent.obtain(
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
                deviceId,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
            )
        }
        try {
            val accepted = method.invoke(manager, event, 2) as? Boolean ?: false
            if (!accepted) throw RemoteException("Android rejected the injected touch event")
        } catch (e: InvocationTargetException) {
            throw RemoteException("Touch injection failed: ${e.targetException.message}").apply {
                initCause(e.targetException)
            }
        } catch (e: RemoteException) {
            throw e
        } catch (e: Exception) {
            throw RemoteException("Touch injection failed: ${e.message}").apply { initCause(e) }
        } finally {
            event.recycle()
        }
    }

    private fun unavailable(): RemoteException {
        val cause = initializationError
        return RemoteException(
            "Shizuku input injection is unavailable" +
                (cause?.message?.let { ": $it" } ?: "")
        ).apply {
            if (cause != null) initCause(cause)
        }
    }
}
