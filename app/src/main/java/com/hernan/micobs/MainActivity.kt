package com.hernan.micobs

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.*
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var urlText: TextView
    private lateinit var startButton: Button
    private lateinit var muteButton: Button
    private lateinit var levelBar: ProgressBar
    private lateinit var gainLabel: TextView
    private lateinit var sourceGroup: RadioGroup

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 150)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(20))
            setBackgroundColor(Color.parseColor("#121212"))
        }

        fun label(text: String, size: Float = 15f, color: String = "#DDDDDD", bold: Boolean = false) =
            TextView(this).apply {
                this.text = text
                textSize = size
                setTextColor(Color.parseColor(color))
                if (bold) typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(6), 0, dp(6))
            }

        root.addView(label("Mic OBS", 26f, "#FFFFFF", true))
        root.addView(label("Usa tu celular como micrófono inalámbrico para OBS.", 14f, "#AAAAAA"))

        statusText = label("Detenido", 16f, "#FF8A80", true)
        root.addView(statusText)

        root.addView(label("URL para OBS (Fuente multimedia):", 13f, "#AAAAAA"))
        urlText = label("", 18f, "#80D8FF", true).apply { setTextIsSelectable(true) }
        root.addView(urlText)

        root.addView(label("Nivel del micrófono", 13f, "#AAAAAA"))
        levelBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(18))
        }
        root.addView(levelBar)

        gainLabel = label("Ganancia: 100%", 13f, "#AAAAAA")
        root.addView(gainLabel)
        root.addView(SeekBar(this).apply {
            max = 400
            progress = (MicService.gain * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    MicService.gain = p / 100f
                    gainLabel.text = "Ganancia: $p%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        root.addView(label("Tipo de audio (se aplica al iniciar)", 13f, "#AAAAAA"))
        sourceGroup = RadioGroup(this).apply {
            addView(radio(MicService.SOURCE_MIC, "Micrófono normal"))
            addView(radio(MicService.SOURCE_VOICE, "Voz (reduce eco y ruido)"))
            addView(radio(MicService.SOURCE_RAW, "Sin procesar (música / instrumentos)"))
            check(MicService.SOURCE_VOICE + 100)
        }
        root.addView(sourceGroup)

        startButton = Button(this).apply {
            textSize = 18f
            setOnClickListener { if (MicService.running) stopMic() else askPermissionsAndStart() }
        }
        root.addView(startButton, LinearLayout.LayoutParams(MATCH_PARENT, dp(60)).apply { topMargin = dp(16) })

        muteButton = Button(this).apply {
            setOnClickListener { MicService.muted = !MicService.muted }
        }
        root.addView(muteButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        root.addView(label(
            "El PC y el celular deben estar en la misma red WiFi. " +
            "Puedes apagar la pantalla: el audio sigue saliendo mientras veas la notificación.",
            12f, "#888888"
        ).apply { gravity = Gravity.START })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun radio(id: Int, text: String) = RadioButton(this).apply {
        this.id = id + 100
        this.text = text
        setTextColor(Color.WHITE)
    }

    private fun refresh() {
        val ips = localIps()
        urlText.text = if (ips.isEmpty()) "Conéctate a una red WiFi"
        else ips.joinToString("\n") { "http://$it:${MicService.PORT}/mic.wav" }

        val err = MicService.lastError
        when {
            err != null && !MicService.running -> {
                statusText.text = err
                statusText.setTextColor(Color.parseColor("#FF8A80"))
            }
            MicService.running -> {
                val n = MicService.clientCount
                statusText.text = if (n > 0) "● EN VIVO · $n conectado(s)" else "● Transmitiendo · esperando a OBS…"
                statusText.setTextColor(Color.parseColor(if (n > 0) "#69F0AE" else "#FFD740"))
            }
            else -> {
                statusText.text = "Detenido"
                statusText.setTextColor(Color.parseColor("#FF8A80"))
            }
        }
        levelBar.progress = if (MicService.running) MicService.level else 0
        startButton.text = if (MicService.running) "DETENER" else "INICIAR MICRÓFONO"
        muteButton.text = if (MicService.muted) "🔇 Silenciado (toca para activar)" else "Silenciar"
        muteButton.isEnabled = MicService.running
        for (i in 0 until sourceGroup.childCount) sourceGroup.getChildAt(i).isEnabled = !MicService.running
    }

    // ---------------------------------------------------------------- permisos / servicio

    private fun askPermissionsAndStart() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startMic() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startMic()
        } else {
            Toast.makeText(this, "Sin permiso de micrófono no se puede transmitir", Toast.LENGTH_LONG).show()
        }
    }

    private fun startMic() {
        val source = sourceGroup.checkedRadioButtonId - 100
        val i = Intent(this, MicService::class.java)
            .setAction(MicService.ACTION_START)
            .putExtra(MicService.EXTRA_SOURCE, source)
        ContextCompat.startForegroundService(this, i)
    }

    private fun stopMic() {
        startService(Intent(this, MicService::class.java).setAction(MicService.ACTION_STOP))
    }

    /** IPs IPv4 locales (WiFi o hotspot), WiFi primero. */
    private fun localIps(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.name.startsWith("rmnet") && !it.name.startsWith("ccmni") }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { it.hostAddress ?: "" } }
            .filter { it.startsWith("192.168.") || it.startsWith("10.") || it.matches(Regex("^172\\.(1[6-9]|2\\d|3[01])\\..*")) }
            .distinct()
    } catch (e: Exception) {
        emptyList()
    }
}
