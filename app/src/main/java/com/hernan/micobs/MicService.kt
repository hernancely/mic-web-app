package com.hernan.micobs

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Servicio en primer plano que:
 *  1. Graba el micrófono (PCM 16 bits, mono, 48 kHz).
 *  2. Sirve ese audio como un WAV "infinito" por HTTP en http://IP_DEL_CELULAR:8080/mic.wav
 *     para que OBS lo lea con una "Fuente multimedia" (Media Source).
 */
class MicService : Service() {

    companion object {
        const val TAG = "MicOBS"
        const val ACTION_START = "com.hernan.micobs.START"
        const val ACTION_STOP = "com.hernan.micobs.STOP"
        const val EXTRA_SOURCE = "source"

        const val SOURCE_MIC = 0
        const val SOURCE_VOICE = 1      // cancelación de eco/ruido del sistema
        const val SOURCE_RAW = 2        // sin procesar (ideal para música)

        const val PORT = 8080
        const val SAMPLE_RATE = 48000
        private const val CHUNK_MS = 20
        private const val CHUNK_BYTES = SAMPLE_RATE * 2 * CHUNK_MS / 1000   // 1920 bytes
        private const val MAX_QUEUE = 25                                      // ~0.5 s máx. de retraso

        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "mic_obs"

        // Estado que la pantalla lee periódicamente
        @Volatile var running = false
        @Volatile var level = 0              // 0..100
        @Volatile var clientCount = 0
        @Volatile var gain = 1.0f
        @Volatile var muted = false
        @Volatile var lastError: String? = null
    }

    private class Client(val socket: Socket) {
        val queue = ArrayBlockingQueue<ByteArray>(MAX_QUEUE)
    }

    private val clients = CopyOnWriteArrayList<Client>()
    private var serverSocket: ServerSocket? = null
    private var recordThread: Thread? = null
    private var serverThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEverything()
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_STICKY

        val source = intent?.getIntExtra(EXTRA_SOURCE, SOURCE_MIC) ?: SOURCE_MIC
        startAsForeground()
        acquireLocks()
        lastError = null
        running = true
        startServer()
        startRecording(source)
        return START_STICKY
    }

    override fun onDestroy() {
        stopEverything()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- notificación

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Micrófono para OBS", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MicService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Mic OBS transmitiendo")
            .setContentText("Puerto $PORT · toca para abrir")
            .setContentIntent(openApp)
            .addAction(0, "Detener", stop)
            .setOngoing(true)
            .build()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notif, type)
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MicOBS::audio").apply { acquire() }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "MicOBS::wifi").apply { acquire() }
    }

    // ---------------------------------------------------------------- grabación

    @SuppressLint("MissingPermission")
    private fun startRecording(source: Int) {
        recordThread = Thread({ recordLoop(source) }, "mic-record").also { it.start() }
    }

    @SuppressLint("MissingPermission")
    private fun recordLoop(source: Int) {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val audioSource = when (source) {
                SOURCE_VOICE -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
                SOURCE_RAW -> MediaRecorder.AudioSource.UNPROCESSED
                else -> MediaRecorder.AudioSource.MIC
            }
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val bufSize = maxOf(minBuf * 2, CHUNK_BYTES * 4)

            var record = AudioRecord(audioSource, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, bufSize)
            if (record.state != AudioRecord.STATE_INITIALIZED && audioSource != MediaRecorder.AudioSource.MIC) {
                // Algunos celulares no soportan UNPROCESSED: volvemos al micrófono normal
                record.release()
                record = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                lastError = "No se pudo abrir el micrófono"
                record.release()
                running = false
                stopSelf()
                return
            }

            var ns: NoiseSuppressor? = null
            if (source == SOURCE_VOICE && NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
            }

            val buf = ByteArray(CHUNK_BYTES)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            record.startRecording()
            try {
                while (running) {
                    val n = record.read(buf, 0, CHUNK_BYTES)
                    if (n <= 0) continue

                    // Ganancia, silencio y nivel de pico
                    var peak = 0
                    val g = if (muted) 0f else gain
                    var i = 0
                    while (i + 1 < n) {
                        val s = bb.getShort(i).toInt()
                        val v = (s * g).toInt().coerceIn(-32768, 32767)
                        bb.putShort(i, v.toShort())
                        val a = abs(v)
                        if (a > peak) peak = a
                        i += 2
                    }
                    level = peak * 100 / 32768

                    if (clients.isEmpty()) continue
                    val chunk = buf.copyOf(n)
                    for (c in clients) {
                        if (!c.queue.offer(chunk)) {
                            // El cliente va atrasado: descartamos lo viejo para no acumular retraso
                            c.queue.clear()
                            c.queue.offer(chunk)
                        }
                    }
                }
            } finally {
                try { record.stop() } catch (_: Exception) {}
                ns?.release()
                record.release()
                level = 0
            }
    }

    // ---------------------------------------------------------------- servidor HTTP

    private fun startServer() {
        serverThread = Thread({
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
                serverSocket = ss
                while (running) {
                    val s = ss.accept()
                    Thread({ handleClient(s) }, "mic-client").start()
                }
            } catch (e: Exception) {
                if (running) {
                    lastError = "Error del servidor: ${e.message}"
                    Log.e(TAG, "server", e)
                }
            }
        }, "mic-server").also { it.start() }
    }

    private fun handleClient(socket: Socket) {
        socket.tcpNoDelay = true
        val client = Client(socket)
        try {
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = reader.readLine() ?: return
            // Consumir cabeceras
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val path = requestLine.split(" ").getOrNull(1) ?: "/"
            val out = socket.getOutputStream()

            when {
                path.startsWith("/mic") -> {
                    out.write(("HTTP/1.1 200 OK\r\n" +
                            "Content-Type: audio/wav\r\n" +
                            "Cache-Control: no-cache, no-store\r\n" +
                            "Connection: close\r\n\r\n").toByteArray())
                    out.write(wavHeader())
                    out.flush()
                    clients.add(client)
                    clientCount = clients.size
                    stream(client, out)
                }
                path == "/" || path.startsWith("/index") -> {
                    val html = """
                        <!doctype html><html><head><meta charset="utf-8">
                        <meta name="viewport" content="width=device-width">
                        <title>Mic OBS</title></head>
                        <body style="font-family:sans-serif;padding:20px">
                        <h2>Mic OBS</h2>
                        <p>URL para OBS: <b>http://${socket.localAddress.hostAddress}:$PORT/mic.wav</b></p>
                        <p>Prueba (tendrá algo de retraso en el navegador):</p>
                        <audio controls src="/mic.wav"></audio>
                        </body></html>
                    """.trimIndent().toByteArray()
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                            "Content-Length: ${html.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    out.write(html)
                    out.flush()
                }
                else -> {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                }
            }
        } catch (_: Exception) {
            // cliente desconectado
        } finally {
            clients.remove(client)
            clientCount = clients.size
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun stream(client: Client, out: OutputStream) {
        while (running && !client.socket.isClosed) {
            val chunk = client.queue.poll(1, TimeUnit.SECONDS) ?: continue
            out.write(chunk)
        }
    }

    /** Cabecera WAV con tamaño "infinito" para streaming en vivo. */
    private fun wavHeader(): ByteArray {
        val channels = 1
        val bits = 16
        val byteRate = SAMPLE_RATE * channels * bits / 8
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(-1)            // 0xFFFFFFFF
            put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16)
            putShort(1)                                       // PCM
            putShort(channels.toShort())
            putInt(SAMPLE_RATE)
            putInt(byteRate)
            putShort((channels * bits / 8).toShort())
            putShort(bits.toShort())
            put("data".toByteArray()); putInt(-1)
        }.array()
    }

    // ---------------------------------------------------------------- parada

    private fun stopEverything() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        for (c in clients) try { c.socket.close() } catch (_: Exception) {}
        clients.clear()
        clientCount = 0
        recordThread?.join(500)
        recordThread = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock = null
    }
}
