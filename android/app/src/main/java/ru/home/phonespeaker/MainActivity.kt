package ru.home.phonespeaker

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread

/**
 * Два режима:
 *  - телевизор (Android TV, SberBox, Yandex Module): передача звука ТВ на телефон
 *    ([CaptureService]);
 *  - телефон/планшет: приём звука ([PlaybackService]) и виджет.
 */
class MainActivity : Activity() {

    private lateinit var ipField: EditText
    private lateinit var portField: EditText
    private lateinit var connectButton: Button
    private lateinit var statusView: TextView
    private lateinit var volumeBar: SeekBar

    private val prefs by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }

    private val isTv: Boolean by lazy {
        (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) ==
            Configuration.UI_MODE_TYPE_TELEVISION
    }

    private val labelSize: Float get() = if (isTv) 20f else 14f
    private val fieldSize: Float get() = if (isTv) 22f else 16f
    private val gapPx: Int
        get() = ((if (isTv) 14 else 10) * resources.displayMetrics.density).toInt()

    private val uiHandler = Handler(Looper.getMainLooper())
    private var lastShownStatus: String? = null

    private val pollTask = object : Runnable {
        override fun run() {
            if (isTv) {
                connectButton.text =
                    if (CaptureService.running) "Остановить передачу" else "Начать передачу звука"
                if (CaptureService.status != lastShownStatus) {
                    lastShownStatus = CaptureService.status
                    statusView.text = CaptureService.status
                }
            } else {
                connectButton.text =
                    if (PlaybackService.running) getString(R.string.disconnect)
                    else getString(R.string.connect)
                if (PlaybackService.status != lastShownStatus) {
                    lastShownStatus = PlaybackService.status
                    statusView.text = PlaybackService.status
                }
            }
            uiHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isTv) {
            buildSenderUi()
        } else {
            buildReceiverUi()
            ipField.setText(prefs.getString("ip", ""))
            portField.setText(prefs.getInt("port", 9000).toString())
            volumeBar.progress = prefs.getInt("volume", 100)
            if (ipField.text.isNullOrBlank()) discoverPc()
        }
        uiHandler.post(pollTask)
    }

    // ------------------------------------------------------------------ UI

    private fun newLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = ((if (isTv) 48 else 20) * resources.displayMetrics.density).toInt()
        setPadding(pad, pad, pad, pad)
        setBackgroundColor(0xFF0B1220.toInt())
    }

    private fun addTo(layout: LinearLayout, view: View, margin: Int = gapPx) {
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        params.topMargin = margin
        layout.addView(view, params)
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = labelSize
        setTextColor(0xFFB6C4DA.toInt())
    }

    private fun show(layout: LinearLayout) {
        setContentView(ScrollView(this).apply {
            setBackgroundColor(0xFF0B1220.toInt())
            addView(layout)
        })
    }

    private fun buildSenderUi() {
        val layout = newLayout()
        addTo(layout, TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 36f
            setTextColor(0xFFE3EAF5.toInt())
        })
        statusView = TextView(this).apply {
            text = CaptureService.status
            textSize = labelSize
            setTextColor(0xFFB6C4DA.toInt())
        }
        addTo(layout, statusView)
        connectButton = Button(this).apply {
            text = "Начать передачу звука"
            setOnClickListener {
                if (CaptureService.running) stopCapture() else requestCapture()
            }
        }
        addTo(layout, connectButton)
        addTo(layout, label(
            "Телефон и телевизор должны быть в одной Wi-Fi сети. " +
                "В приложении на телефоне введите IP телевизора и порт ${CaptureService.PORT} " +
                "или нажмите «Найти компьютер в сети».\n\n" +
                "Захватывается только звук приложений, которые разрешают запись своего звука. " +
                "Защищённое видео (Netflix, Кинопоиск и т.п.) обычно записать нельзя."
        ))
        addAuthor(layout)
        show(layout)
        connectButton.requestFocus()
    }

    private fun buildReceiverUi() {
        val layout = newLayout()
        addTo(layout, TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 26f
            setTextColor(0xFFE3EAF5.toInt())
        })

        addTo(layout, label("IP компьютера или телевизора"))
        ipField = EditText(this).apply {
            hint = "192.168.1.155"
            textSize = fieldSize
            setTextColor(0xFFE3EAF5.toInt())
            setHintTextColor(0xFF808080.toInt())
            inputType = InputType.TYPE_CLASS_TEXT
        }
        addTo(layout, ipField)

        addTo(layout, label("Порт"))
        portField = EditText(this).apply {
            hint = "9000"
            textSize = fieldSize
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(0xFFE3EAF5.toInt())
            setHintTextColor(0xFF808080.toInt())
        }
        addTo(layout, portField)

        addTo(layout, Button(this).apply {
            text = "Найти компьютер в сети"
            setOnClickListener { discoverPc() }
        })

        addTo(layout, label("Громкость"))
        volumeBar = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    prefs.edit().putInt("volume", progress).apply()
                    if (PlaybackService.running) {
                        startService(
                            Intent(this@MainActivity, PlaybackService::class.java)
                                .setAction(PlaybackService.ACTION_VOLUME)
                                .putExtra(PlaybackService.EXTRA_VOLUME, progress)
                        )
                    }
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        addTo(layout, volumeBar)

        connectButton = Button(this).apply {
            text = getString(R.string.connect)
            setOnClickListener {
                if (PlaybackService.running) disconnect() else connect()
            }
        }
        addTo(layout, connectButton)

        statusView = TextView(this).apply {
            text = "Запустите передачу на ПК или телевизоре."
            textSize = labelSize
            setTextColor(0xFFB6C4DA.toInt())
        }
        addTo(layout, statusView)

        addAuthor(layout)
        show(layout)
    }

    private fun addAuthor(layout: LinearLayout) {
        addTo(
            layout,
            TextView(this).apply {
                text = "Автор: keiththerapist"
                textSize = if (isTv) 16f else 12f
                setTextColor(0xFF6B7A90.toInt())
            },
            gapPx * 3,
        )
    }

    // ---------------------------------------------------- поиск в сети

    /** Автопоиск: рассылаем запрос и ждём ответ сервера ПК или телевизора. */
    private fun discoverPc() {
        setStatus("Ищу компьютер в сети…")
        thread(name = "discovery", isDaemon = true) {
            val sock = DatagramSocket()
            try {
                sock.broadcast = true
                sock.soTimeout = 3000
                val message = "PHONE-SPEAKER?".toByteArray()
                sock.send(
                    DatagramPacket(
                        message,
                        message.size,
                        InetAddress.getByName("255.255.255.255"),
                        CaptureService.DISCOVERY_PORT,
                    )
                )
                val buffer = ByteArray(1024)
                val packet = DatagramPacket(buffer, buffer.size)
                sock.receive(packet)
                val answer = JSONObject(String(packet.data, 0, packet.length))
                val ip = packet.address.hostAddress ?: ""
                val name = answer.optString("name", ip)
                val port = answer.optInt("port", 9000)
                runOnUiThread {
                    ipField.setText(ip)
                    portField.setText(port.toString())
                }
                setStatus("Найден источник: $name ($ip)")
            } catch (e: Exception) {
                setStatus("Источник не найден. Введите IP вручную.")
            } finally {
                sock.close()
            }
        }
    }

    // ------------------------------------------------- приёмник (телефон)

    private fun connect() {
        val ip = ipField.text.toString().trim()
        val port = portField.text.toString().trim().toIntOrNull() ?: 9000
        if (ip.isEmpty()) {
            setStatus("Введите IP компьютера")
            return
        }
        prefs.edit().putString("ip", ip).putInt("port", port).apply()
        val intent = Intent(this, PlaybackService::class.java)
            .setAction(PlaybackService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun disconnect() {
        startService(
            Intent(this, PlaybackService::class.java).setAction(PlaybackService.ACTION_STOP)
        )
    }

    // ------------------------------------------------ источник (телевизор)

    private fun requestCapture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            setStatus("Захват звука работает на Android 10 и новее")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        val manager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    private fun stopCapture() {
        stopService(Intent(this, CaptureService::class.java))
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                requestCapture()
            } else {
                setStatus("Без разрешения на запись звука захват невозможен")
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                val intent = Intent(this, CaptureService::class.java)
                    .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(CaptureService.EXTRA_DATA, data)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
            } else {
                setStatus("Захват звука не разрешён")
            }
        }
    }

    // -------------------------------------------------------------- прочее

    private fun setStatus(text: String) {
        statusView.text = text
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(pollTask)
        super.onDestroy()
    }

    private companion object {
        const val REQ_PROJECTION = 1
        const val REQ_MIC = 2
    }
}
