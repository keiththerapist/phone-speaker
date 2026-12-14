package ru.home.phonespeaker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Захватывает звук, который играет на устройстве (телевизор / приставка),
 * и раздаёт его по TCP подключённому телефону.
 *
 * Работает в foreground-сервисе, поэтому захват продолжается, когда
 * пользователь открывает другое приложение и смотрит телевизор.
 */
class CaptureService : Service() {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var audioRecord: AudioRecord? = null
    private var mediaProjection: MediaProjection? = null
    private val clients = CopyOnWriteArrayList<SenderClient>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running.get()) return START_NOT_STICKY

        startForegroundCompat()
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        if (resultCode == 0 || data == null) {
            status = "Нет разрешения на захват звука"
            stopSelf()
            return START_NOT_STICKY
        }
        startCapture(resultCode, data)
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Передача звука",
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle("Телефон-колонка")
            .setContentText("Передача звука с телевизора на телефон")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Остановить",
                PendingIntent.getService(
                    this,
                    1,
                    Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            PendingIntent.FLAG_IMMUTABLE
                        } else {
                            0
                        }),
                ),
            )
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        val manager =
            getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, data)
        if (projection == null) {
            status = "Нет доступа к захвату звука"
            stopSelf()
            return
        }
        mediaProjection = projection

        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val record = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuffer * 2, 16384))
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: Exception) {
            status = "Не удалось открыть захват: ${e.message}"
            projection.stop()
            mediaProjection = null
            stopSelf()
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            status = "Захват звука недоступен на этом устройстве"
            record.release()
            projection.stop()
            mediaProjection = null
            stopSelf()
            return
        }
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))
            }
        } catch (e: Exception) {
            status = "Не удалось открыть порт $PORT: ${e.message}"
            record.release()
            projection.stop()
            mediaProjection = null
            stopSelf()
            return
        }

        audioRecord = record
        serverSocket = server
        running.set(true)
        Companion.running = true
        record.startRecording()
        status = "Передача идёт: на телефоне подключитесь к ${localIp()}:$PORT"

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (Companion.running) stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        thread(name = "sender-accept", isDaemon = true) {
            try {
                while (running.get()) {
                    val client = SenderClient(server.accept())
                    clients.add(client)
                    status = "Телефон подключён. Звук идёт с телевизора на телефон."
                }
            } catch (_: Exception) {
            }
        }

        // Отвечаем на поиск из приложения на телефоне, чтобы IP не набирать вручную.
        thread(name = "sender-discovery", isDaemon = true) {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
                val buffer = ByteArray(1024)
                while (running.get()) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    sock.receive(packet)
                    if (String(packet.data, 0, packet.length).trim() != "PHONE-SPEAKER?") {
                        continue
                    }
                    val answer =
                        "{\"app\":\"phone-speaker\",\"name\":\"${Build.MODEL}\",\"port\":$PORT}"
                    val bytes = answer.toByteArray()
                    sock.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
                }
            } catch (_: Exception) {
            } finally {
                sock?.close()
            }
        }

        thread(name = "sender-capture", isDaemon = true) {
            val buffer = ByteArray(CHUNK_BYTES)
            while (running.get()) {
                val read = record.read(buffer, 0, buffer.size)
                if (read <= 0) continue
                val frame = ByteArray(read + 4)
                frame[0] = (read ushr 24).toByte()
                frame[1] = (read ushr 16).toByte()
                frame[2] = (read ushr 8).toByte()
                frame[3] = read.toByte()
                System.arraycopy(buffer, 0, frame, 4, read)
                for (client in clients) client.push(frame)
            }
        }
    }

    private fun stopCapture() {
        val wasRunning = running.getAndSet(false)
        Companion.running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        audioRecord?.release()
        audioRecord = null
        for (client in clients) client.close()
        clients.clear()
        val projection = mediaProjection
        mediaProjection = null
        try {
            projection?.stop()
        } catch (_: Exception) {
        }
        if (wasRunning) status = "Передача остановлена"
    }

    private fun localIp(): String {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress ?: "IP телевизора"
        } catch (e: Exception) {
            "IP телевизора"
        }
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "ru.home.phonespeaker.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val PORT = 9000
        const val DISCOVERY_PORT = 9001
        const val SAMPLE_RATE = 48000
        private const val CHUNK_BYTES = 8192
        private const val CHANNEL_ID = "capture"
        private const val NOTIFICATION_ID = 1

        @Volatile
        var running: Boolean = false

        @Volatile
        var status: String = "Нажмите «Начать передачу» и подключите телефон к этому телевизору."
    }
}

/** Один подключённый телефон при передаче с телевизора. */
private class SenderClient(private val socket: Socket) {
    private val queue = ArrayBlockingQueue<ByteArray>(8)

    @Volatile
    private var alive = true

    init {
        thread(name = "sender-client", isDaemon = true) { run() }
    }

    fun push(frame: ByteArray) {
        if (!alive) return
        if (!queue.offer(frame)) {
            queue.poll()
            queue.offer(frame)
        }
    }

    fun close() {
        alive = false
        queue.clear()
        queue.offer(ByteArray(0))
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private fun run() {
        try {
            val out = socket.getOutputStream()
            out.write(HEADER)
            out.flush()
            while (alive) {
                val frame = queue.take()
                if (frame.isEmpty()) break
                out.write(frame)
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            alive = false
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private companion object {
        val HEADER = "{\"rate\":48000,\"channels\":2,\"bits\":16}\n".toByteArray()
    }
}
