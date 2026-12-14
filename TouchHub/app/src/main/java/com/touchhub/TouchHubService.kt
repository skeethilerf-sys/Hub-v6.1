package com.touchhub

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.hypot
import rikka.shizuku.Shizuku

/**
 * Servicio de accesibilidad: dibuja los controles encima de cualquier app y convierte
 * cada toque en un gesto inyectado en la zona destino marcada.
 * No pide eventos de accesibilidad: no lee el contenido de la pantalla.
 */
class TouchHubService : AccessibilityService(), ControlListener, EditPanel.Callbacks {

    companion object {
        @Volatile
        var instance: TouchHubService? = null
    }

    private fun unbindFailedShizukuService() {
        try {
            Shizuku.unbindUserService(userServiceArgs(), shizukuConnection, true)
        } catch (e: Exception) {
            Log.w("TouchHub", "No se pudo limpiar el servicio Shizuku fallido", e)
        }
    }

    private lateinit var wm: WindowManager
    private lateinit var engine: GestureEngine
    private val ui = Handler(Looper.getMainLooper())
    private var remoteInput: IRemoteInputService? = null
    private var userServiceBound = false
    private var userServiceBinding = false
    private var inputStatus = "Accesibilidad activa"
    private val shizukuPointers = mutableSetOf<Int>()

    private var cfg: HubConfig? = null
    private var pendingCfg: HubConfig? = null
    private var landscape = false
    private var density = 1f
    private var sw = 0
    private var sh = 0

    private var editing = false
    private var controlsVisible = true
    private var selected: Control? = null

    private var panelX = 0
    private var panelY = 0

    // Joystick "fijado": el toque en el juego se mantiene después de soltar el dedo.
    // Android cancela los toques inyectados mientras hay un dedo real en pantalla,
    // así que el toque se suspende mientras tocas algo y se reanuda al soltar.
    private var latched: Control? = null
    private var latchVx = 0f
    private var latchVy = 0f
    private var touchesDown = 0
    private var activeStick: Control? = null
    private var activeStickVx = 0f
    private var activeStickVy = 0f
    private val pendingShizukuSticks = mutableSetOf<Int>()

    private val allViews = mutableListOf<View>()
    private val controlViews = LinkedHashMap<Int, BaseControlView>()
    private val markerViews = HashMap<Int, TargetMarkerView>()
    private var bubble: BubbleView? = null
    private var ring: RingView? = null
    private var liveCursor: LiveCursorView? = null
    private var panel: EditPanel? = null
    private var panelView: View? = null
    private var menuView: View? = null

    private val hideMenuRunnable = Runnable { hideMenu() }
    private val resumeRunnable = Runnable {
        val c = latched
        if (c != null && touchesDown == 0 && !engine.isActive(c.id)) {
            // Empieza en el centro (cruz amarilla) y se desliza a la dirección: así el joystick
            // del juego toma el centro correcto.
            val x = c.tx + latchVx * c.reach
            val y = c.ty + latchVy * c.reach
            pressStick(c, x, y, false)
            showLiveCursor(x, y)
        }
    }

    private fun clearLatch() {
        ui.removeCallbacks(resumeRunnable)
        latched?.let { (controlViews[it.id] as? JoystickView)?.latchedRing = false }
        latched = null
        liveCursor?.visibility = View.GONE
    }

    private val shizukuConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            ui.removeCallbacks(shizukuBindTimeout)
            userServiceBinding = false
            if (binder == null || !binder.pingBinder()) {
                remoteInput = null
                userServiceBound = false
                setInputStatus("Accesibilidad activa (binder Shizuku no válido)")
                unbindFailedShizukuService()
                Toast.makeText(this@TouchHubService, "Shizuku no entregó un servicio válido", Toast.LENGTH_LONG).show()
                return
            }
            val input = IRemoteInputService.Stub.asInterface(binder)
            userServiceBound = true
            userServiceBinding = false
            try {
                if (!input.isReady()) {
                    remoteInput = null
                    userServiceBound = false
                    setInputStatus("Accesibilidad activa (Shizuku no pudo inicializar entrada táctil)")
                    unbindFailedShizukuService()
                    Toast.makeText(
                        this@TouchHubService,
                        "Shizuku conectado, pero Android no permite inyectar toques",
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }
                remoteInput = input
                setInputStatus("Shizuku activo")
                Toast.makeText(this@TouchHubService, "Shizuku conectado: entrada activa", Toast.LENGTH_SHORT).show()
                switchActiveStickToShizuku(input)
            } catch (e: android.os.RemoteException) {
                Log.e("TouchHub", "No se pudo inicializar la entrada Shizuku", e)
                remoteInput = null
                userServiceBound = false
                setInputStatus("Accesibilidad activa (falló Shizuku)")
                unbindFailedShizukuService()
                Toast.makeText(this@TouchHubService, "Falló la entrada Shizuku: ${e.message}", Toast.LENGTH_LONG).show()
                return
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            ui.removeCallbacks(shizukuBindTimeout)
            remoteInput = null
            userServiceBound = false
            userServiceBinding = false
            shizukuPointers.clear()
            pendingShizukuSticks.clear()
            setInputStatus("Accesibilidad activa (Shizuku desconectado)")
        }
    }

    private val shizukuBinderReceived = Shizuku.OnBinderReceivedListener { setupShizukuInput() }
    private val shizukuBinderDead = Shizuku.OnBinderDeadListener {
        ui.removeCallbacks(shizukuBindTimeout)
        remoteInput = null
        userServiceBound = false
        userServiceBinding = false
        shizukuPointers.clear()
        pendingShizukuSticks.clear()
        setInputStatus("Accesibilidad activa (Shizuku detenido)")
    }
    private val shizukuBindTimeout = Runnable {
        if (userServiceBinding) {
            userServiceBinding = false
            setInputStatus("Shizuku no respondió (pulsa Conectar para reintentar)")
            Toast.makeText(this, "Shizuku no respondió; puedes reintentar desde la app", Toast.LENGTH_LONG).show()
        }
    }

    private fun userServiceArgs() = Shizuku.UserServiceArgs(
        ComponentName(packageName, RemoteInputService::class.java.name)
    ).daemon(false).processNameSuffix("touchhub-input").debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private fun setupShizukuInput() {
        try {
            if (Shizuku.getBinder() == null) {
                if (remoteInput == null) setInputStatus("Accesibilidad activa (inicia Shizuku)")
                return
            }
            if (Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                if (remoteInput == null) setInputStatus("Accesibilidad activa (falta autorizar Shizuku)")
                return
            }
            if (userServiceBound || userServiceBinding) return
            userServiceBinding = true
            setInputStatus("Conectando con Shizuku…")
            Shizuku.bindUserService(userServiceArgs(), shizukuConnection)
            ui.removeCallbacks(shizukuBindTimeout)
            ui.postDelayed(shizukuBindTimeout, 12_000)
        } catch (e: Exception) {
            Log.e("TouchHub", "No se pudo enlazar el servicio de entrada Shizuku", e)
            remoteInput = null
            userServiceBinding = false
            ui.removeCallbacks(shizukuBindTimeout)
            setInputStatus("Accesibilidad activa (error al enlazar Shizuku)")
        }
    }

    fun refreshShizukuInput() {
        setupShizukuInput()
    }

    fun inputBackendStatus(): String = inputStatus

    private fun setInputStatus(status: String) {
        inputStatus = status
    }

    private fun switchActiveStickToShizuku(input: IRemoteInputService) {
        val control = activeStick ?: return
        engine.release(control.id)
        pendingShizukuSticks.add(control.id)
        ui.postDelayed({
            if (remoteInput !== input || activeStick?.id != control.id) {
                pendingShizukuSticks.remove(control.id)
                return@postDelayed
            }
            val x = control.tx + activeStickVx * control.reach
            val y = control.ty + activeStickVy * control.reach
            try {
                input.press(control.id, control.tx, control.ty)
                input.move(control.id, x, y)
                shizukuPointers.add(control.id)
            } catch (e: android.os.RemoteException) {
                pendingShizukuSticks.remove(control.id)
                disableShizukuInput(e)
                return@postDelayed
            }
            pendingShizukuSticks.remove(control.id)
        }, 120)
    }

    fun isShizukuInputReady(): Boolean =
        try {
            remoteInput?.isReady() == true
        } catch (_: android.os.RemoteException) {
            false
        }

    // ---------------------------------------------------------------- ciclo de vida

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        engine = GestureEngine(this)
        engine.onLost = { if (touchesDown == 0) clearLatch() }
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceived)
        Shizuku.addBinderDeadListener(shizukuBinderDead)
        setupShizukuInput()
        density = resources.displayMetrics.density
        rebuild()
        Toast.makeText(
            this,
            "Hub de Toques activo. Toca la burbuja para abrir el menú.",
            Toast.LENGTH_LONG
        ).show()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        if (::engine.isInitialized) stopInput()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::wm.isInitialized) return
        stopInput()
        // Si se estaba editando, se guardan los cambios de la orientación anterior
        // (landscape todavía vale la orientación vieja) y la edición continúa en la nueva.
        if (editing) cfg?.let { ConfigStore.save(this, landscape, it) }
        pendingCfg = null
        rebuild()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        ui.removeCallbacksAndMessages(null)
        Shizuku.removeBinderReceivedListener(shizukuBinderReceived)
        Shizuku.removeBinderDeadListener(shizukuBinderDead)
        if (::engine.isInitialized) engine.destroy()
        try {
            remoteInput?.destroy()
        } catch (_: Exception) {
        }
        if (userServiceBound) {
            try {
                Shizuku.unbindUserService(
                    userServiceArgs(),
                    shizukuConnection,
                    true
                )
            } catch (_: Exception) {
            }
        }
        if (::wm.isInitialized) removeAll()
        instance = null
    }

    private fun stopInput() {
        clearLatch()
        touchesDown = 0
        activeStick = null
        pendingShizukuSticks.clear()
        engine.releaseAll()
        try {
            remoteInput?.releaseAll()
        } catch (e: android.os.RemoteException) {
            disableShizukuInput(e)
        }
        shizukuPointers.clear()
    }

    // ---------------------------------------------------------------- API pública

    /** Entra en modo edición (también desde el menú de la burbuja o la Activity). */
    fun enterEdit() {
        stopInput()
        editing = true
        controlsVisible = true
        pendingCfg = null
        rebuild()
    }

    /** Borra la configuración guardada y vuelve a la disposición inicial. */
    fun resetToDefaults() {
        stopInput()
        ConfigStore.resetAll(this)
        editing = false
        pendingCfg = null
        rebuild()
    }

    // ---------------------------------------------------------------- ventanas

    private fun screenSize() {
        var w: Int
        var h: Int
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.currentWindowMetrics.bounds
                w = b.width()
                h = b.height()
            } else {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                w = dm.widthPixels
                h = dm.heightPixels
            }
        } catch (e: Exception) {
            w = resources.displayMetrics.widthPixels
            h = resources.displayMetrics.heightPixels
        }
        sw = w
        sh = h
        landscape = w > h
    }

    private fun addOverlay(
        v: View,
        w: Int,
        h: Int,
        x: Int,
        y: Int,
        touchable: Boolean = true,
        gravity: Int = Gravity.TOP or Gravity.START
    ) {
        // FLAG_SPLIT_TOUCH: permite tener un dedo en el joystick y otro en un botón a la vez.
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_SPLIT_TOUCH
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = gravity
        lp.x = x
        lp.y = y
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        try {
            wm.addView(v, lp)
            allViews.add(v)
        } catch (e: Exception) {
            // Si el sistema rechaza la ventana, se omite ese control.
        }
    }

    private fun moveOverlay(v: View, cx: Float, cy: Float, size: Float) {
        val lp = v.layoutParams as? WindowManager.LayoutParams ?: return
        lp.width = size.toInt()
        lp.height = size.toInt()
        lp.x = (cx - size / 2f).toInt()
        lp.y = (cy - size / 2f).toInt()
        try {
            wm.updateViewLayout(v, lp)
        } catch (e: Exception) {
        }
        v.invalidate()
    }

    private fun removeAll() {
        ui.removeCallbacks(hideMenuRunnable)
        for (v in allViews) {
            try {
                wm.removeView(v)
            } catch (e: Exception) {
            }
        }
        allViews.clear()
        controlViews.clear()
        markerViews.clear()
        bubble = null
        ring = null
        liveCursor = null
        panel = null
        panelView = null
        menuView = null
    }

    // ---------------------------------------------------------------- construcción

    private fun rebuild() {
        removeAll()
        screenSize()
        val c = pendingCfg ?: ConfigStore.load(this, landscape, sw, sh, density)
        pendingCfg = null
        cfg = c

        if (!editing) addBubble(c)
        if (editing) buildEdit(c) else if (controlsVisible) buildPlay(c)
    }

    private fun addBubble(c: HubConfig) {
        val size = 46f * density
        val v = BubbleView(
            this,
            getCenter = { Pair(c.bubbleX, c.bubbleY) },
            onTap = { toggleMenu(c) },
            onLong = { enterEdit() },
            onMove = { x, y ->
                if (menuView != null) hideMenu()
                c.bubbleX = x.coerceIn(0f, sw.toFloat())
                c.bubbleY = y.coerceIn(0f, sh.toFloat())
                bubble?.let { moveOverlay(it, c.bubbleX, c.bubbleY, size) }
            },
            onEnd = { ConfigStore.save(this, landscape, c) }
        )
        v.controlsShown = controlsVisible
        addOverlay(v, size.toInt(), size.toInt(), (c.bubbleX - size / 2).toInt(), (c.bubbleY - size / 2).toInt())
        bubble = v
    }

    // ---------------------------------------------------------------- menú de la burbuja

    private fun hideMenu() {
        ui.removeCallbacks(hideMenuRunnable)
        menuView?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
            allViews.remove(it)
        }
        menuView = null
    }

    private fun toggleMenu(c: HubConfig) {
        if (menuView != null) {
            hideMenu()
            return
        }
        val d = density
        fun item(text: String, onClick: () -> Unit): TextView {
            val t = TextView(this)
            t.text = text
            t.setTextColor(Color.WHITE)
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            t.typeface = Typeface.DEFAULT_BOLD
            t.gravity = Gravity.CENTER
            t.setOnClickListener { onClick() }
            return t
        }

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val bg = GradientDrawable()
        bg.setColor(Color.parseColor("#EE263238"))
        bg.cornerRadius = 22f * d
        row.background = bg
        row.addView(
            item(if (controlsVisible) "Ocultar" else "Mostrar") { hideMenu(); toggleControls() },
            LinearLayout.LayoutParams(0, -1, 1f)
        )
        row.addView(item("Editar") { hideMenu(); enterEdit() }, LinearLayout.LayoutParams(0, -1, 1f))

        val w = (160 * d).toInt()
        val h = (44 * d).toInt()
        val bs = 46f * d
        var x = (c.bubbleX + bs / 2f + 6 * d).toInt()
        if (x + w > sw) x = (c.bubbleX - bs / 2f - 6 * d).toInt() - w
        val y = (c.bubbleY - h / 2f).toInt().coerceIn(0, (sh - h).coerceAtLeast(0))
        addOverlay(row, w, h, x.coerceAtLeast(0), y)
        menuView = row
        ui.postDelayed(hideMenuRunnable, 4000)
    }

    private fun toggleControls() {
        stopInput()
        controlsVisible = !controlsVisible
        rebuild()
    }

    private fun makeControlView(ctl: Control): BaseControlView =
        if (ctl.kind == Kind.JOYSTICK) JoystickView(this, ctl, this) else HubButtonView(this, ctl, this)

    private fun buildPlay(c: HubConfig) {
        for (ctl in c.controls) {
            if (!ctl.enabled) continue
            val v = makeControlView(ctl)
            v.alpha = c.opacity
            addOverlay(
                v, ctl.size.toInt(), ctl.size.toInt(),
                (ctl.cx - ctl.size / 2f).toInt(), (ctl.cy - ctl.size / 2f).toInt()
            )
            controlViews[ctl.id] = v
        }
        c.controls.firstOrNull { it.kind == Kind.JOYSTICK && it.enabled }?.let {
            val cursor = LiveCursorView(this)
            liveCursor = cursor
            cursor.visibility = View.GONE
            val size = (28f * density).toInt()
            addOverlay(cursor, size, size, it.tx.toInt(), it.ty.toInt(), touchable = false)
        }
    }

    private fun buildEdit(c: HubConfig) {
        for (ctl in c.controls) {
            val v = makeControlView(ctl)
            v.editMode = true
            v.alpha = if (ctl.enabled) 1f else 0.35f
            addOverlay(
                v, ctl.size.toInt(), ctl.size.toInt(),
                (ctl.cx - ctl.size / 2f).toInt(), (ctl.cy - ctl.size / 2f).toInt()
            )
            controlViews[ctl.id] = v
        }
        val m = 48f * density
        for (ctl in c.controls) {
            val mv = TargetMarkerView(
                this, ctl,
                onSelect = { select(it) },
                onMove = { ct, x, y -> onTargetDragged(ct, x, y) }
            )
            mv.visibility = if (ctl.enabled) View.VISIBLE else View.INVISIBLE
            addOverlay(mv, m.toInt(), m.toInt(), (ctl.tx - m / 2f).toInt(), (ctl.ty - m / 2f).toInt())
            markerViews[ctl.id] = mv
        }
        // Anillo de alcance del joystick (oculto hasta que se selecciona). Va debajo del panel.
        c.controls.firstOrNull { it.kind == Kind.JOYSTICK }?.let { j ->
            val size = j.reach * 2f
            val rv = RingView(this)
            addOverlay(
                rv, size.toInt(), size.toInt(),
                (j.tx - size / 2f).toInt(), (j.ty - size / 2f).toInt(), touchable = false
            )
            rv.visibility = View.GONE
            ring = rv
        }
        addPanel()
        select(c.controls.firstOrNull { it.enabled } ?: c.controls.first())
    }

    // ---------------------------------------------------------------- panel de edición

    private fun panelW() = (236 * density).toInt()

    private fun panelKey() = if (landscape) "panel_land" else "panel_port"

    private fun loadPanelPos() {
        val s = getSharedPreferences("touchhub", MODE_PRIVATE).getString(panelKey(), null)
        val p = s?.split(",")
        val sx = p?.getOrNull(0)?.toIntOrNull()
        val sy = p?.getOrNull(1)?.toIntOrNull()
        if (sx != null && sy != null) {
            panelX = sx
            panelY = sy
        } else {
            panelX = if (landscape) (8 * density).toInt() else ((sw - panelW()) / 2)
            panelY = (8 * density).toInt()
        }
        panelX = panelX.coerceIn(0, (sw - panelW()).coerceAtLeast(0))
        panelY = panelY.coerceIn(0, (sh - (40 * density).toInt()).coerceAtLeast(0))
    }

    private fun addPanel() {
        val p = EditPanel(this, this)
        panel = p
        panelView = p.view
        loadPanelPos()
        addOverlay(p.view, panelW(), WindowManager.LayoutParams.WRAP_CONTENT, panelX, panelY)
    }

    override fun getPanelPos(): Pair<Int, Int> = Pair(panelX, panelY)

    override fun onPanelMoved(x: Int, y: Int) {
        val v = panelView ?: return
        val lp = v.layoutParams as? WindowManager.LayoutParams ?: return
        panelX = x.coerceIn(0, (sw - panelW()).coerceAtLeast(0))
        panelY = y.coerceIn(0, (sh - (40 * density).toInt()).coerceAtLeast(0))
        lp.x = panelX
        lp.y = panelY
        try {
            wm.updateViewLayout(v, lp)
        } catch (e: Exception) {
        }
    }

    override fun onPanelDropped() {
        getSharedPreferences("touchhub", MODE_PRIVATE).edit()
            .putString(panelKey(), "$panelX,$panelY").apply()
    }

    // ---------------------------------------------------------------- selección y anillo

    private fun select(ctl: Control) {
        selected = ctl
        for ((id, v) in controlViews) v.selectedInEditor = (id == ctl.id)
        for ((id, v) in markerViews) v.highlighted = (id == ctl.id)
        panel?.bind(ctl, cfg?.opacity ?: 0.7f)
        updateRing()
    }

    private fun updateRing() {
        val rv = ring ?: return
        val ctl = selected
        if (!editing || ctl == null || ctl.kind != Kind.JOYSTICK) {
            rv.visibility = View.GONE
            return
        }
        rv.visibility = View.VISIBLE
        moveOverlay(rv, ctl.tx, ctl.ty, ctl.reach * 2f)
    }

    // ---------------------------------------------------------------- ControlListener (juego)

    private fun disableShizukuInput(error: android.os.RemoteException) {
        Log.e("TouchHub", "Entrada Shizuku desactivada; se usará accesibilidad", error)
        try {
            remoteInput?.releaseAll()
        } catch (_: android.os.RemoteException) {
        }
        remoteInput = null
        userServiceBound = false
        userServiceBinding = false
        shizukuPointers.clear()
        pendingShizukuSticks.clear()
        unbindFailedShizukuService()
        setInputStatus("Accesibilidad activa (falló Shizuku)")
        Toast.makeText(this, "Falló Shizuku; usando accesibilidad", Toast.LENGTH_SHORT).show()
    }

    private fun showLiveCursor(x: Float, y: Float) {
        liveCursor?.let {
            it.visibility = View.VISIBLE
            moveOverlay(it, x, y, 28f * density)
        }
    }

    private fun tapButton(c: Control) {
        try {
            val input = remoteInput
            if (input != null) {
                input.tap(c.tx, c.ty)
                return
            }
        } catch (e: android.os.RemoteException) {
            disableShizukuInput(e)
        }
        engine.tap(c.id, c.tx, c.ty)
    }

    private fun pressButton(c: Control) {
        try {
            val input = remoteInput
            if (input != null) {
                input.press(c.id, c.tx, c.ty)
                return
            }
        } catch (e: android.os.RemoteException) {
            disableShizukuInput(e)
        }
        engine.press(c.id, c.tx, c.ty, false)
    }

    private fun releaseButton(c: Control) {
        try {
            val input = remoteInput
            if (input != null) {
                input.release(c.id)
                return
            }
        } catch (e: android.os.RemoteException) {
            disableShizukuInput(e)
        }
        engine.release(c.id)
    }

    private fun pressStick(c: Control, x: Float, y: Float, limited: Boolean) {
        try {
            val input = remoteInput
            if (input != null) {
                if (pendingShizukuSticks.contains(c.id)) return
                if (shizukuPointers.add(c.id)) input.press(c.id, c.tx, c.ty)
                input.move(c.id, x, y)
                return
            }
        } catch (e: android.os.RemoteException) {
            disableShizukuInput(e)
        }
        if (!engine.isActive(c.id)) engine.press(c.id, c.tx, c.ty, limited)
        engine.move(c.id, x, y)
    }

    private fun releaseStick(c: Control) {
        try {
            val input = remoteInput
            if (input != null) {
                input.release(c.id)
                shizukuPointers.remove(c.id)
                return
            }
        } catch (e: android.os.RemoteException) {
            disableShizukuInput(e)
        }
        engine.release(c.id)
    }

    private fun touchStart() {
        touchesDown++
        ui.removeCallbacks(resumeRunnable)
        latched?.let {
            engine.drop(it.id)
            try {
                remoteInput?.release(it.id)
                shizukuPointers.remove(it.id)
            } catch (e: android.os.RemoteException) {
                disableShizukuInput(e)
            }
        }
    }

    private fun touchEnd() {
        touchesDown = (touchesDown - 1).coerceAtLeast(0)
        if (touchesDown == 0 && latched != null) ui.postDelayed(resumeRunnable, 60)
    }

    override fun onDown(c: Control) {
        touchStart()
        if (c.hold) pressButton(c) else tapButton(c)
    }

    override fun onUp(c: Control) {
        if (c.hold) releaseButton(c)
        touchEnd()
    }

    override fun onStickStart(c: Control) {
        activeStick = c
        activeStickVx = 0f
        activeStickVy = 0f
        touchStart()
    }

    override fun onStick(c: Control, vx: Float, vy: Float) {
        activeStick = c
        activeStickVx = vx
        activeStickVy = vy
        val x = c.tx + vx * c.reach
        val y = c.ty + vy * c.reach
        showLiveCursor(x, y)
        pressStick(c, x, y, !c.sticky)
    }

    override fun onStickEnd(c: Control, vx: Float, vy: Float) {
        activeStickVx = vx
        activeStickVy = vy
        activeStick = null
        pendingShizukuSticks.remove(c.id)
        if (c.sticky) {
            if (hypot(vx, vy) < 0.08f) {
                latched = null
                releaseStick(c)
                liveCursor?.visibility = View.GONE
            } else {
                latched = c
                latchVx = vx
                latchVy = vy
                showLiveCursor(c.tx + vx * c.reach, c.ty + vy * c.reach)
            }
        } else {
            releaseStick(c)
            liveCursor?.visibility = View.GONE
        }
        touchEnd()
    }

    // ---------------------------------------------------------------- ControlListener (edición)

    override fun onSelect(c: Control) {
        if (editing) select(c)
    }

    override fun onDragged(c: Control, cx: Float, cy: Float) {
        c.cx = cx.coerceIn(0f, sw.toFloat())
        c.cy = cy.coerceIn(0f, sh.toFloat())
        controlViews[c.id]?.let { moveOverlay(it, c.cx, c.cy, c.size) }
    }

    private fun onTargetDragged(c: Control, x: Float, y: Float) {
        c.tx = x.coerceIn(0f, sw.toFloat())
        c.ty = y.coerceIn(0f, sh.toFloat())
        markerViews[c.id]?.let { moveOverlay(it, c.tx, c.ty, 48f * density) }
        if (selected?.id == c.id) updateRing()
    }

    // ---------------------------------------------------------------- EditPanel.Callbacks

    override fun onSizeChanged(c: Control, sizePx: Float) {
        c.size = sizePx
        controlViews[c.id]?.let { moveOverlay(it, c.cx, c.cy, c.size) }
    }

    override fun onReachChanged(c: Control, reachPx: Float) {
        c.reach = reachPx
        updateRing()
    }

    override fun onEnabledChanged(c: Control, enabled: Boolean) {
        c.enabled = enabled
        controlViews[c.id]?.alpha = if (enabled) 1f else 0.35f
        markerViews[c.id]?.visibility = if (enabled) View.VISIBLE else View.INVISIBLE
    }

    override fun onHoldChanged(c: Control, hold: Boolean) {
        c.hold = hold
    }

    override fun onStickyChanged(c: Control, sticky: Boolean) {
        c.sticky = sticky
    }

    override fun onColorChanged(c: Control, color: Int) {
        c.color = color
        controlViews[c.id]?.invalidate()
    }

    override fun onShapeChanged(c: Control, shape: Int) {
        c.shape = shape
        controlViews[c.id]?.invalidate()
    }

    override fun onOpacityChanged(opacity: Float) {
        cfg?.opacity = opacity
    }

    override fun onSave() {
        cfg?.let { ConfigStore.save(this, landscape, it) }
        editing = false
        rebuild()
        Toast.makeText(this, "Guardado", Toast.LENGTH_SHORT).show()
    }

    override fun onCancel() {
        editing = false
        rebuild()
    }

    override fun onReset() {
        pendingCfg = HubConfig.defaults(sw, sh, density)
        selected = null
        rebuild()
    }
}
