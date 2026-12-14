package ru.home.phonespeaker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Приём звука на телефоне. Работает в foreground-сервисе:
 * звук продолжается при выключенном экране, а виджет и уведомление
 * могут включать и выключать его без открытия приложения.
 */
class PlaybackService : Service() {

    private val running = AtomicBoolean(false)
    @Volatile private var socket: Socket? = null
    @Volatile private var track: AudioTrack? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopPlayback()
            ACTION_VOLUME -> track?.setVolume(intent.getIntExtra(EXTRA_VOLUME, 100) / 100f)
            else -> if (!running.get()) startPlayback()
        }
        return START_NOT_STICKY
    }

    private fun startPlayback() {
        startForegroundCompat()
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        val ip = prefs.getString("ip", "")?.trim().orEmpty()
        if (ip.isEmpty()) {
            status = "Сначала укажите IP в приложении"
            stopSelf()
            return
        }
        val port = prefs.getInt("port", 9000)
        val volume = prefs.getInt("volume", 100) / 100f
        running.set(true)
        Companion.running = true
        status = "Подключение к $ip:$port…"
        SpeakerWidgetProvider.refresh(this)
        thread(name = "player", isDaemon = true) { playbackLoop(ip, port, volume) }
    }

    private fun playbackLoop(ip: String, port: Int, volume: Float) {
        var localTrack: AudioTrack? = null
        var localSocket: Socket? = null
        try {
            val s = Socket()
            s.connect(InetSocketAddress(ip, port), 5000)
            localSocket = s
            socket = s
            s.soTimeout = 5000
            val input = DataInputStream(s.getInputStream())
            val headerLine = readLine(input) ?: error("Нет ответа от сервера")
            s.soTimeout = 0
            val header = JSONObject(headerLine)
            val rate = header.optInt("rate", 48000)
            val channels = header.optInt("channels", 2)
            val player = createTrack(rate, channels)
            localTrack = player
            track = player
            player.setVolume(volume)

            // Немного накопим до старта, чтобы звук не дёргался.
            var primed = 0
            val needPrime = rate * channels * 2 * PREBUFFER_MS / 1000
            while (primed < needPrime && running.get()) {
                val frame = readFrame(input) ?: break
                writeTrack(player, frame)
                primed += frame.size
            }
            if (running.get()) {
                player.play()
                status = "Играет: $rate Гц, $channels кан."
                SpeakerWidgetProvider.refresh(this)
                while (running.get()) {
                    val frame = readFrame(input) ?: break
                    writeTrack(player, frame)
                }
            }
        } catch (e: Exception) {
            if (running.get()) status = "Ошибка: ${e.message}"
        } finally {
            val wasRunning = running.getAndSet(false)
            Companion.running = false
            localTrack?.run {
                pause()
                flush()
                release()
            }
            if (track === localTrack) track = null
            try {
                localSocket?.close()
            } catch (_: Exception) {
            }
            socket = null
            if (wasRunning) status = "Соединение закрыто"
            SpeakerWidgetProvider.refresh(this)
            stopSelf()
        }
    }

    private fun stopPlayback() {
        running.set(false)
        Companion.running = false
        status = "Отключено"
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        SpeakerWidgetProvider.refresh(this)
        stopSelf()
    }

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Воспроизведение",
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            pendingFlags,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PlaybackService::class.java).setAction(ACTION_STOP),
            pendingFlags,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle("Телефон-колонка")
            .setContentText("Звук с ПК или телевизора")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Остановить", stopIntent)
            .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    private val pendingFlags: Int
        get() = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_IMMUTABLE
            } else {
                0
            })

    private fun createTrack(rate: Int, channels: Int): AudioTrack {
        val channelMask =
            if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuffer = AudioTrack.getMinBufferSize(
            rate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(minBuffer * 2, 8192)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            @Suppress("DEPRECATION")
            return AudioTrack(
                AudioManager.STREAM_MUSIC,
                rate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
                AudioTrack.MODE_STREAM,
            )
        }
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun writeTrack(track: AudioTrack, frame: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            track.write(frame, 0, frame.size, AudioTrack.WRITE_NON_BLOCKING)
        } else {
            @Suppress("DEPRECATION")
            track.write(frame, 0, frame.size)
        }
    }

    /** Читает кадр «4 байта длины + данные». null — соединение закончилось. */
    private fun readFrame(input: DataInputStream): ByteArray? {
        val lengthBytes = ByteArray(4)
        var read = 0
        while (read < 4) {
            val count = input.read(lengthBytes, read, 4 - read)
            if (count < 0) return null
            read += count
        }
        val length = ((lengthBytes[0].toInt() and 0xFF) shl 24) or
            ((lengthBytes[1].toInt() and 0xFF) shl 16) or
            ((lengthBytes[2].toInt() and 0xFF) shl 8) or
            (lengthBytes[3].toInt() and 0xFF)
        if (length <= 0 || length > 1_000_000) return null
        val frame = ByteArray(length)
        input.readFully(frame)
        return frame
    }

    /** Читает строку до \n (заголовок с форматом). */
    private fun readLine(input: DataInputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (builder.isEmpty()) null else builder.toString()
            if (b == '\n'.code) return builder.toString().trimEnd('\r')
            builder.append(b.toChar())
            if (builder.length > 10_000) return null
        }
    }

    override fun onDestroy() {
        running.set(false)
        Companion.running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "ru.home.phonespeaker.START"
        const val ACTION_STOP = "ru.home.phonespeaker.STOP"
        const val ACTION_VOLUME = "ru.home.phonespeaker.VOLUME"
        const val EXTRA_VOLUME = "volume"
        private const val PREBUFFER_MS = 130
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 2

        @Volatile
        var running: Boolean = false

        @Volatile
        var status: String = "Не подключено"
    }
}
