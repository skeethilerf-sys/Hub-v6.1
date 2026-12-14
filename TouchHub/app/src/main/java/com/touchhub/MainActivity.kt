package com.touchhub

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private lateinit var status: TextView
    private val ui = Handler(Looper.getMainLooper())
    private var resumed = false
    private val statusRefresh = object : Runnable {
        override fun run() {
            if (!resumed) return
            updateStatus()
            ui.postDelayed(this, 500)
        }
    }
    private val permissionListener =
        Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                TouchHubService.instance?.refreshShizukuInput()
            } else {
                Toast.makeText(this, "Permiso de Shizuku denegado", Toast.LENGTH_LONG).show()
            }
            updateStatus()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addRequestPermissionResultListener(permissionListener)
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(20), dp(28), dp(20), dp(20))

        val title = TextView(this)
        title.text = "Hub de Toques"
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
        title.setTextColor(Color.BLACK)
        col.addView(title)

        status = TextView(this)
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        status.setPadding(0, dp(10), 0, dp(14))
        col.addView(status)

        fun button(text: String, onClick: () -> Unit) {
            val b = Button(this)
            b.text = text
            b.isAllCaps = false
            b.setOnClickListener { onClick() }
            col.addView(
                b,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = dp(8) }
            )
        }

        button("1. Activar el servicio (Ajustes de accesibilidad)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        button("2. Autorizar / conectar Shizuku") {
            if (Shizuku.getBinder() == null) {
                Toast.makeText(this, "Instalá y iniciá Shizuku primero", Toast.LENGTH_LONG).show()
            } else if (Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                TouchHubService.instance?.refreshShizukuInput()
                Toast.makeText(this, "Conectando el backend de Shizuku…", Toast.LENGTH_SHORT).show()
            } else {
                Shizuku.requestPermission(1001)
            }
        }
        button("Editar controles (te lleva de vuelta al juego)") {
            val s = TouchHubService.instance
            if (s == null) {
                Toast.makeText(this, "Primero activá el servicio", Toast.LENGTH_SHORT).show()
            } else {
                s.enterEdit()
                moveTaskToBack(true)
            }
        }
        button("Restablecer disposición inicial") {
            val s = TouchHubService.instance
            if (s == null) {
                ConfigStore.resetAll(this)
            } else {
                s.resetToDefaults()
            }
            Toast.makeText(this, "Restablecido", Toast.LENGTH_SHORT).show()
        }

        val help = TextView(this)
        help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        help.setTextColor(Color.DKGRAY)
        help.setPadding(0, dp(12), 0, 0)
        help.text = """
Cómo se usa
• Burbuja azul: tócala para abrir un menú (Ocultar/Mostrar y Editar sin salir del juego). Arrástrala para moverla.
• En edición: arrastrá cada control donde quieras y arrastrá su cruz a la zona del juego que debe tocarse.
• El panel de edición es compacto, se mueve arrastrando su título (✥) y se minimiza con «–». Tiene tamaño, color, forma, modo y transparencia.
• Panel táctil: arrastrá el dedo dentro del círculo para mover el toque del juego libremente; la cruz celeste marca el destino.
• Después de autorizar Shizuku, espera a que el estado diga «Shizuku activo». Si indica que no respondió, vuelve a pulsar «Autorizar / conectar Shizuku».
• Pon las cruces lejos de los controles: si una cruz queda debajo de un botón, el toque lo recibe el botón y no el juego.
• La disposición se guarda por separado en vertical y en horizontal.

Aviso: algunos juegos online ignoran los toques simulados o prohíben herramientas de este tipo. Usalo bajo tu responsabilidad.
        """.trimIndent()
        col.addView(help)

        val scroll = ScrollView(this)
        scroll.addView(col)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        TouchHubService.instance?.refreshShizukuInput()
        updateStatus()
        ui.removeCallbacks(statusRefresh)
        ui.post(statusRefresh)
    }

    override fun onPause() {
        resumed = false
        ui.removeCallbacks(statusRefresh)
        super.onPause()
    }

    private fun updateStatus() {
        val on = TouchHubService.instance != null
        val backend = TouchHubService.instance?.inputBackendStatus() ?: "Accesibilidad activa"
        status.text = if (on) {
            "Servicio: ACTIVO\nEntrada: $backend"
        } else {
            "Servicio: apagado"
        }
        status.setTextColor(
            when {
                !on -> Color.parseColor("#C62828")
                backend == "Shizuku activo" -> Color.parseColor("#2E7D32")
                backend.startsWith("Conectando") -> Color.parseColor("#EF6C00")
                backend.startsWith("Accesibilidad activa (") -> Color.parseColor("#EF6C00")
                else -> Color.parseColor("#546E7A")
            }
        )
    }

    override fun onDestroy() {
        ui.removeCallbacks(statusRefresh)
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        super.onDestroy()
    }
}
