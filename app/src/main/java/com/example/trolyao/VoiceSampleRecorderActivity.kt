package com.example.trolyao

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * In-app dataset collector using the same 16kHz VOICE_RECOGNITION + NoiseSuppressor pipeline
 * as the live assistant so training audio matches runtime OPPO A6 Pro mic acoustics.
 */
class VoiceSampleRecorderActivity : AppCompatActivity() {

    companion object {
        const val ACTION_RECORDER_STATE = "com.example.trolyao.ACTION_RECORDER_STATE"
        const val EXTRA_RECORDING = "extra_recording"

        private const val SAMPLE_RATE = 16000
        private const val CHANNEL_IN = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val MIN_COMMAND_MS = 300
        private const val MIN_PEAK_AMPLITUDE = 40
    }

    data class CommandPreset(val label: String, val suggestedPhrase: String, val targetCount: Int)

    private val presets = mutableListOf(
        CommandPreset("lockdown", "Đóng băng hệ thống (hoặc câu bạn chọn)", 25),
        CommandPreset("lock_screen", "Chế độ ngủ đông (hoặc Tắt màn hình đi)", 25),
        CommandPreset("light", "Bật công tắc đèn (hoặc Chế độ chiếu sáng)", 20),
        CommandPreset("time", "Kiểm tra đồng hồ (hoặc Bây giờ mấy giờ rồi)", 20),
        CommandPreset("override", "Bật chế độ tập trung", 20),
        CommandPreset("trigger_relax", "Chế độ giải lao", 20),
        CommandPreset("mute_notifications", "Tạm tắt thông báo / Im lặng mười phút", 20),
        CommandPreset("unmute_notifications", "Bật đọc thông báo", 15),
        CommandPreset("trigger_assistant", "Mở trợ lý Google", 20),
        CommandPreset("background", "Tạp âm phòng / nói chuyện bình thường", 5)
    )

    private var selectedIndex = 0
    private val uiHandler = Handler(Looper.getMainLooper())

    private lateinit var datasetRoot: File
    private lateinit var chipRow: LinearLayout
    private lateinit var txtSelectedHint: TextView
    private lateinit var txtStatus: TextView
    private lateinit var rmsBar: ProgressBar
    private lateinit var btnHoldRecord: Button
    private lateinit var btnToggleContinuous: Button
    private lateinit var btnPlayLast: Button
    private lateinit var btnDeleteLast: Button

    private val chipButtons = mutableListOf<Button>()
    private var lastSavedFile: File? = null

    @Volatile
    private var isRecording = false
    private var recordThread: Thread? = null
    private var activeRecorder: AudioRecord? = null
    private var activeNoiseSuppressor: NoiseSuppressor? = null
    private var activeTrack: AudioTrack? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#000000")

        datasetRoot = File(getExternalFilesDir(null), "kws_dataset").apply { mkdirs() }
        discoverCustomLabels()

        buildUi()
        refreshSelectionUi()
    }

    override fun onResume() {
        super.onResume()
        sendBroadcast(
            Intent(ACTION_RECORDER_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_RECORDING, true)
        )
    }

    override fun onPause() {
        stopRecordingIfActive(saveClip = false)
        stopPlayback()
        sendBroadcast(
            Intent(ACTION_RECORDER_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_RECORDING, false)
        )
        super.onPause()
    }

    private fun discoverCustomLabels() {
        val known = presets.map { it.label }.toSet()
        datasetRoot.listFiles()
            ?.filter { it.isDirectory && it.name !in known }
            ?.sortedBy { it.name }
            ?.forEach { dir ->
                presets.add(CommandPreset(dir.name, "Lệnh tùy chỉnh", 20))
            }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#05080C"))
            setPadding(48, 48, 48, 48)
        }

        val header = TextView(this).apply {
            text = "JARVIS VOICE RECORDER"
            setTextColor(Color.parseColor("#00FFFF"))
            textSize = 20f
            typeface = Typeface.create("sans-serif-light", Typeface.BOLD)
            letterSpacing = 0.14f
        }

        val sub = TextView(this).apply {
            text = "Thu trên mic OPPO (16kHz PCM) — bạn đọc câu nào cho mỗi lệnh cũng được, nhớ nói cả gần, xa 2-3m và nói nhỏ."
            setTextColor(Color.parseColor("#90A4AE"))
            textSize = 12f
            setPadding(0, 8, 0, 24)
        }

        val scrollChips = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        scrollChips.addView(chipRow)
        rebuildChips()

        txtSelectedHint = TextView(this).apply {
            setTextColor(Color.parseColor("#E0F7FA"))
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 28, 0, 10)
        }

        txtStatus = TextView(this).apply {
            text = "Sẵn sàng thu âm."
            setTextColor(Color.parseColor("#80CBC4"))
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, 18)
        }

        rmsBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }

        btnHoldRecord = createButton("GIỮ ĐỂ THU LỆNH", "#00E5FF", "#082026").apply {
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (!isRecording) {
                            startCapture(isBackgroundMode = false)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (isRecording) {
                            stopRecordingIfActive(saveClip = true)
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        btnToggleContinuous = createButton("THU NỀN LIÊN TỤC (15-60s)", "#FFB300", "#1F1700").apply {
            setOnClickListener {
                if (isRecording) {
                    stopRecordingIfActive(saveClip = true)
                } else {
                    val bgIdx = presets.indexOfFirst { it.label == "background" }
                    if (bgIdx >= 0) {
                        selectedIndex = bgIdx
                        refreshSelectionUi()
                    }
                    startCapture(isBackgroundMode = true)
                }
            }
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }
        btnPlayLast = createButton("NGHE LẠI", "#80CBC4", "#0A1B1A").apply {
            setOnClickListener { playLastClip() }
        }
        btnDeleteLast = createButton("XÓA MẪU VỪA THU", "#FF5252", "#240B0B").apply {
            setOnClickListener { deleteLastClip() }
        }
        val halfParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(8, 12, 8, 12)
        }
        actionRow.addView(btnPlayLast, halfParams)
        actionRow.addView(btnDeleteLast, halfParams)

        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }
        val btnAddLabel = createButton("+ THÊM NHÃN MỚI", "#B388FF", "#160D26").apply {
            setOnClickListener { showAddLabelDialog() }
        }
        val btnSyncWifi = createButton("GỬI WI-FI SANG PC", "#69F0AE", "#092115").apply {
            setOnClickListener { showWifiSyncDialog() }
        }
        utilRow.addView(btnAddLabel, halfParams)
        utilRow.addView(btnSyncWifi, halfParams)

        val btnClose = createButton("QUAY LẠI", "#78909C", "#0F1417").apply {
            setOnClickListener { finish() }
        }

        val txtPathHint = TextView(this).apply {
            text = "Lưu tại: ${datasetRoot.absolutePath}\nKhông có dây cáp? Chạy receive_server.py trên PC rồi bấm GỬI WI-FI."
            setTextColor(Color.parseColor("#607D8B"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(0, 20, 0, 0)
        }

        val btnParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 14, 0, 14) }

        root.addView(header)
        root.addView(sub)
        root.addView(scrollChips)
        root.addView(txtSelectedHint)
        root.addView(txtStatus)
        root.addView(rmsBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 24))
        root.addView(btnHoldRecord, btnParams)
        root.addView(btnToggleContinuous, btnParams)
        root.addView(actionRow)
        root.addView(utilRow)
        root.addView(btnClose, btnParams)
        root.addView(txtPathHint)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#05080C"))
            addView(root)
        }
        setContentView(scroll)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, scroll).let { controller ->
            controller.hide(WindowInsetsCompat.Type.statusBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        supportActionBar?.hide()
    }

    private fun rebuildChips() {
        chipRow.removeAllViews()
        chipButtons.clear()
        val params = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 0, 16, 0) }

        presets.forEachIndexed { idx, preset ->
            val btn = Button(this).apply {
                textSize = 12f
                isAllCaps = false
                setPadding(28, 18, 28, 18)
                setOnClickListener {
                    if (isRecording) return@setOnClickListener
                    selectedIndex = idx
                    refreshSelectionUi()
                }
            }
            chipButtons.add(btn)
            chipRow.addView(btn, params)
        }
    }

    private fun countFilesFor(label: String): Int {
        val dir = File(datasetRoot, label)
        if (!dir.exists()) return 0
        return dir.listFiles { f -> f.isFile && f.extension.equals("wav", ignoreCase = true) }?.size ?: 0
    }

    private fun refreshSelectionUi() {
        presets.forEachIndexed { idx, _ ->
            val label = presets[idx].label
            val count = countFilesFor(label)
            val btn = chipButtons[idx]
            val selected = idx == selectedIndex
            btn.text = "$label ($count)"
            val strokeColor = if (selected) "#00FFFF" else "#37474F"
            val fillColor = if (selected) "#0C2D36" else "#10161D"
            btn.setTextColor(Color.parseColor(if (selected) "#00FFFF" else "#B0BEC5"))
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(fillColor))
                setStroke(3, Color.parseColor(strokeColor))
                cornerRadius = 16f
            }
        }

        val current = presets[selectedIndex]
        val count = countFilesFor(current.label)
        txtSelectedHint.text = "Nhãn: ${current.label} — ${current.suggestedPhrase} ($count/${current.targetCount})"
        btnPlayLast.isEnabled = lastSavedFile?.exists() == true
        btnDeleteLast.isEnabled = lastSavedFile?.exists() == true
    }

    @SuppressLint("MissingPermission")
    private fun startCapture(isBackgroundMode: Boolean) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "Thiếu quyền Micro (RECORD_AUDIO)", Toast.LENGTH_SHORT).show()
            return
        }

        stopPlayback()
        val label = presets[selectedIndex].label
        val minBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_IN, ENCODING).coerceAtLeast(2048)
        val bufferBytes = maxOf(minBytes * 4, SAMPLE_RATE * 2)

        val recorder = createRecorder(bufferBytes)
        if (recorder == null) {
            txtStatus.text = "Không mở được AudioRecord."
            return
        }

        activeRecorder = recorder
        isRecording = true

        if (isBackgroundMode) {
            btnToggleContinuous.text = "DỪNG & LƯU NỀN ($label)"
            txtStatus.text = "Đang thu tạp âm / nói thường cho [$label]..."
        } else {
            btnHoldRecord.text = "ĐANG THU... THẢ ĐỂ LƯU"
            txtStatus.text = "Đang thu \"$label\"..."
        }

        recordThread = Thread({
            val pcmOut = ByteArrayOutputStream()
            val frame = ShortArray(512)
            val byteBuf = ByteBuffer.allocate(frame.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            var peakAmplitude = 0

            try {
                recorder.startRecording()
                while (isRecording) {
                    val read = recorder.read(frame, 0, frame.size)
                    if (read <= 0) continue

                    var sqSum = 0.0
                    for (i in 0 until read) {
                        val s = frame[i].toInt()
                        val a = abs(s)
                        if (a > peakAmplitude) peakAmplitude = a
                        sqSum += s * s
                    }
                    val rmsNorm = sqrt(sqSum / read) / 32768.0
                    val barPct = (rmsNorm * 450.0).toInt().coerceIn(0, 100)
                    val sec = pcmOut.size() / (SAMPLE_RATE * 2.0)

                    uiHandler.post {
                        rmsBar.progress = barPct
                        if (isRecording) {
                            txtStatus.text = "Đang thu [$label]: ${"%.2f".format(sec)}s | RMS=${"%.4f".format(rmsNorm)}"
                        }
                    }

                    byteBuf.clear()
                    for (i in 0 until read) {
                        byteBuf.putShort(frame[i])
                    }
                    pcmOut.write(byteBuf.array(), 0, read * 2)
                }
            } catch (e: Exception) {
                uiHandler.post { txtStatus.text = "Lỗi thu âm: ${e.message}" }
            } finally {
                releaseRecorder()
                val rawBytes = pcmOut.toByteArray()
                val durationMs = (rawBytes.size * 1000L) / (SAMPLE_RATE * 2L)
                uiHandler.post {
                    rmsBar.progress = 0
                    btnHoldRecord.text = "GIỮ ĐỂ THU LỆNH"
                    btnToggleContinuous.text = "THU NỀN LIÊN TỤC (15-60s)"
                    finalizeClip(label, rawBytes, durationMs, peakAmplitude)
                }
            }
        }, "Jarvis-SampleRecorder").apply { start() }
    }

    @Volatile
    private var shouldSaveOnStop = true

    private fun stopRecordingIfActive(saveClip: Boolean) {
        shouldSaveOnStop = saveClip
        isRecording = false
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(bufferBytes: Int): AudioRecord? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in sources) {
            val candidate = AudioRecord(src, SAMPLE_RATE, CHANNEL_IN, ENCODING, bufferBytes)
            if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                releaseNoiseSuppressor()
                if (NoiseSuppressor.isAvailable()) {
                    activeNoiseSuppressor = NoiseSuppressor.create(candidate.audioSessionId)?.apply {
                        enabled = true
                    }
                }
                return candidate
            }
            candidate.release()
        }
        return null
    }

    private fun releaseNoiseSuppressor() {
        try {
            activeNoiseSuppressor?.release()
        } catch (_: Exception) {
        }
        activeNoiseSuppressor = null
    }

    private fun releaseRecorder() {
        releaseNoiseSuppressor()
        try {
            activeRecorder?.stop()
        } catch (_: Exception) {
        }
        try {
            activeRecorder?.release()
        } catch (_: Exception) {
        }
        activeRecorder = null
    }

    private fun finalizeClip(label: String, pcmBytes: ByteArray, durationMs: Long, peak: Int) {
        if (!shouldSaveOnStop) {
            txtStatus.text = "Đã hủy bản thu."
            return
        }
        if (durationMs < MIN_COMMAND_MS) {
            txtStatus.text = "Quá ngắn (${durationMs}ms < ${MIN_COMMAND_MS}ms) — giữ lâu hơn chút."
            return
        }
        if (label != "background" && peak < MIN_PEAK_AMPLITUDE) {
            txtStatus.text = "Không thấy tiếng (peak=$peak) — kiểm tra micro."
            return
        }

        val dir = File(datasetRoot, label).apply { mkdirs() }
        val outFile = File(dir, "${label}_${System.currentTimeMillis()}.wav")
        writeWavFile(outFile, pcmBytes, SAMPLE_RATE, 1, 16)
        lastSavedFile = outFile
        txtStatus.text = "Đã lưu: ${outFile.name} (${"%.2f".format(durationMs / 1000.0)}s, peak=$peak)"
        refreshSelectionUi()
    }

    private fun writeWavFile(file: File, pcmData: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + pcmData.size)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmData.size)
        }.array()

        FileOutputStream(file).use { fos ->
            fos.write(header)
            fos.write(pcmData)
        }
    }

    private fun playLastClip() {
        val file = lastSavedFile ?: return
        if (!file.exists()) return
        stopPlayback()

        val allBytes = file.readBytes()
        if (allBytes.size <= 44) return
        val pcmLen = allBytes.size - 44

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(ENCODING)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(pcmLen)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()

        track.write(allBytes, 44, pcmLen)
        track.play()
        activeTrack = track
        txtStatus.text = "Đang phát: ${file.name}"
    }

    private fun stopPlayback() {
        try {
            activeTrack?.stop()
            activeTrack?.release()
        } catch (_: Exception) {
        }
        activeTrack = null
    }

    private fun deleteLastClip() {
        val file = lastSavedFile ?: return
        if (file.exists() && file.delete()) {
            txtStatus.text = "Đã xóa: ${file.name}"
            lastSavedFile = null
            refreshSelectionUi()
        }
    }

    private fun showAddLabelDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val inputLabel = EditText(this).apply {
            hint = "Mã lệnh (vd: open_music)"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val inputPhrase = EditText(this).apply {
            hint = "Câu đọc gợi ý (vd: Jarvis mở nhạc)"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        container.addView(inputLabel)
        container.addView(inputPhrase)

        AlertDialog.Builder(this)
            .setTitle("Thêm nhãn lệnh mới")
            .setView(container)
            .setPositiveButton("Thêm") { _, _ ->
                val rawLabel = inputLabel.text.toString().trim().lowercase()
                    .replace(Regex("[^a-z0-9_]+"), "_")
                    .trim('_')
                if (rawLabel.isEmpty()) {
                    Toast.makeText(this, "Tên nhãn không hợp lệ", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val existingIdx = presets.indexOfFirst { it.label == rawLabel }
                if (existingIdx >= 0) {
                    selectedIndex = existingIdx
                } else {
                    val phrase = inputPhrase.text.toString().trim().ifEmpty { rawLabel }
                    presets.add(CommandPreset(rawLabel, phrase, 20))
                    rebuildChips()
                    selectedIndex = presets.lastIndex
                }
                refreshSelectionUi()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showWifiSyncDialog() {
        val prefs = getSharedPreferences("jarvis_recorder_prefs", MODE_PRIVATE)
        val input = EditText(this).apply {
            hint = "VD: 192.168.1.10:5050"
            setText(prefs.getString("pc_sync_host", "192.168.1.10:5050"))
            inputType = InputType.TYPE_CLASS_TEXT
        }

        AlertDialog.Builder(this)
            .setTitle("Gửi toàn bộ mẫu .wav sang Laptop (Wi-Fi)")
            .setMessage("Chạy `python trainer/receive_server.py` trên Laptop chung Wi-Fi, rồi nhập IP:PORT hiển thị trên màn hình Laptop:")
            .setView(input)
            .setPositiveButton("Gửi ngay") { _, _ ->
                val host = input.text.toString().trim().removePrefix("http://").removeSuffix("/")
                if (host.isEmpty()) return@setPositiveButton
                prefs.edit().putString("pc_sync_host", host).apply()
                uploadAllSamplesToPc(host)
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun uploadAllSamplesToPc(host: String) {
        val wavFiles = mutableListOf<Pair<String, File>>()
        datasetRoot.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            dir.listFiles { f -> f.isFile && f.extension.equals("wav", ignoreCase = true) }
                ?.forEach { wav -> wavFiles.add(dir.name to wav) }
        }
        if (wavFiles.isEmpty()) {
            txtStatus.text = "Chưa có file .wav nào để gửi."
            return
        }

        txtStatus.text = "Đang gửi ${wavFiles.size} file sang $host..."
        Thread {
            var uploaded = 0
            var failed = 0
            var lastErr = ""
            for ((label, file) in wavFiles) {
                try {
                    val conn = (URL("http://$host/upload/$label/${file.name}").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 5000
                        readTimeout = 10000
                        setRequestProperty("Content-Type", "audio/wav")
                    }
                    file.inputStream().use { input ->
                        conn.outputStream.use { output -> input.copyTo(output) }
                    }
                    if (conn.responseCode in 200..299) {
                        uploaded++
                    } else {
                        failed++
                        lastErr = "HTTP ${conn.responseCode}"
                    }
                    conn.disconnect()
                } catch (e: Exception) {
                    failed++
                    lastErr = e.message ?: "Lỗi kết nối"
                }
            }
            uiHandler.post {
                txtStatus.text = if (failed == 0) {
                    "Đã gửi xong $uploaded/${wavFiles.size} file sang PC!"
                } else {
                    "Gửi $uploaded thành công, $failed lỗi ($lastErr)"
                }
            }
        }.start()
    }

    private fun createButton(label: String, strokeHex: String, fillHex: String): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.parseColor(strokeHex))
            textSize = 13f
            setPadding(28, 30, 28, 30)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(fillHex))
                setStroke(3, Color.parseColor(strokeHex))
                cornerRadius = 12f
            }
        }
    }
}
