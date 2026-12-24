package com.indis.laundry

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** 센서 기록 한 줄 (화면의 이벤트 목록) */
data class SensorEvent(val time: Long, val text: String)

/**
 * 진동 센서 전체 담당: 블루투스 연결 + 실시간 분석 + CSV 기록.
 * 센서 여러 대를 동시에 연결할 수 있고, 센서마다 [SensorUnit]이 따로 분석·기록함.
 * 화면이 바뀌어도 연결이 유지되도록 LaundryStore가 하나만 들고 있음.
 */
class SensorHub(context: Context, private val callbacks: Callbacks) {

    interface Callbacks {
        fun onPhaseChanged(sensor: SensorUnit, phase: WashPhase, previous: WashPhase)
        fun onCollected(sensor: SensorUnit)
        fun onMessage(text: String)
        /** 마지막 탈수 감지 → 약 minutesLeft분 뒤 종료 예상 */
        fun onFinalSpin(sensor: SensorUnit, minutesLeft: Int) {}
    }

    private val prefs = context.getSharedPreferences("indis_sensor", Context.MODE_PRIVATE)
    private val recordingsDir = File(context.filesDir, "recordings").apply { mkdirs() }

    // ---------- 화면에 보여줄 상태 (센서 전체) ----------

    /** 센서 찾는 중인지 */
    var scanning by mutableStateOf(false)
        private set
    /** 이번 실행에서 연결했던 센서들 (연결이 끊겨도 목록과 세탁기 연결은 남아 있음) */
    var sensors by mutableStateOf(listOf<SensorUnit>())
        private set
    /** 센서 화면에서 보고 있는 센서 */
    var selectedId by mutableStateOf<String?>(null)
        private set
    var events by mutableStateOf(listOf<SensorEvent>())
        private set
    var settings by mutableStateOf(loadSettings())
        private set
    /** 연결되어 있는 동안 진동을 계속 저장할지 (1시간마다 새 파일) */
    var autoRecord by mutableStateOf(prefs.getBoolean("autoRecord", true))
        private set
    var recordings by mutableStateOf(listRecordings())
        private set

    val selected: SensorUnit? get() = sensors.firstOrNull { it.id == selectedId } ?: sensors.firstOrNull()
    val connectedSensors: List<SensorUnit> get() = sensors.filter { it.isConnected }
    val isAnyConnected: Boolean get() = sensors.any { it.isConnected }

    fun sensor(id: String): SensorUnit? = sensors.firstOrNull { it.id == id }

    fun select(id: String) {
        selectedId = id
    }

    private val main = Handler(Looper.getMainLooper())
    private val writerThread = Executors.newSingleThreadExecutor()

    private val link = SensorLink(context, object : SensorLink.Listener {
        override fun onScanning(scanning: Boolean, message: String?) {
            this@SensorHub.scanning = scanning
            message?.let {
                callbacks.onMessage(it)
                log(it)
            }
        }

        override fun onSensorStatus(id: String, name: String, status: LinkStatus, message: String?) {
            val unit = sensor(id) ?: SensorUnit(id, name).also {
                sensors = sensors + it
                if (selectedId == null) selectedId = id
            }
            unit.updateStatus(status, message)
        }

        override fun onPacket(id: String, doorOpen: Boolean, samples: IntArray) {
            sensor(id)?.handlePacket(doorOpen, samples)
        }
    })

    fun isBluetoothOn() = link.isBluetoothOn()

    /** 센서 찾기 (찾은 센서 모두 연결, 이미 연결된 센서는 그대로) */
    fun connect() = link.startScan()

    fun stopScan() = link.stopScan()

    fun disconnect(unit: SensorUnit) = link.disconnect(unit.id)

    fun disconnectAll() = link.disconnectAll()

    fun changeAutoRecord(on: Boolean) {
        autoRecord = on
        prefs.edit().putBoolean("autoRecord", on).apply()
        if (on) connectedSensors.forEach { it.startRecording() }
    }

    fun stopAllRecordings() = sensors.forEach { it.stopRecording() }

    // ---------- 판단 기준 (모든 센서가 같이 씀) ----------

    fun updateSettings(s: AnalyzerSettings) {
        settings = s
        sensors.forEach { it.analyzer.settings = s }
        prefs.edit()
            .putFloat("tumble", s.tumbleRmsG)
            .putFloat("spin", s.spinRmsG)
            .putFloat("spinHz", s.spinHz)
            .putInt("stillToDone", s.stillToDoneSec)
            .putInt("stillToDoneNoFinal", s.stillToDoneNoFinalSec)
            .putInt(START_SEC_KEY, s.startSec)
            .apply()
    }

    /** 세탁기가 멈춰 있을 때 누르면, 그 센서의 지금 잡음 3배를 '진동 있음' 기준으로 잡음 */
    fun calibrateStill(unit: SensorUnit) {
        val noise = unit.features.rmsG
        val tumble = (noise * 3f).coerceIn(0.02f, 0.3f)
        val spin = maxOf(settings.spinRmsG, tumble * 4f)
        updateSettings(settings.copy(tumbleRmsG = tumble, spinRmsG = spin))
        callbacks.onMessage(
            String.format(Locale.US, "보정 완료 (%s): 진동 기준 %.3fg", unit.name, tumble),
        )
    }

    private fun loadSettings(): AnalyzerSettings {
        val d = AnalyzerSettings()
        return AnalyzerSettings(
            tumbleRmsG = prefs.getFloat("tumble", d.tumbleRmsG),
            spinRmsG = prefs.getFloat("spin", d.spinRmsG),
            spinHz = prefs.getFloat("spinHz", d.spinHz),
            stillToDoneSec = prefs.getInt("stillToDone", d.stillToDoneSec),
            stillToDoneNoFinalSec = prefs.getInt("stillToDoneNoFinal", d.stillToDoneNoFinalSec),
            startSec = prefs.getInt(START_SEC_KEY, d.startSec),
        )
    }

    fun deleteRecording(file: File) {
        if (sensors.any { it.recordingFile == file }) return
        file.delete()
        recordings = listRecordings()
    }

    private fun listRecordings(): List<File> =
        recordingsDir.listFiles { f -> f.extension == "csv" }?.sortedByDescending { it.lastModified() }.orEmpty()

    private fun log(text: String) {
        events = (listOf(SensorEvent(System.currentTimeMillis(), text)) + events).take(30)
    }

    private companion object {
        const val ROTATE_MILLIS = 60 * 60_000L
        /** 기본값을 2분으로 바꾸면서 새 키를 씀 (예전에 저장된 30초 값이 남지 않게) */
        const val START_SEC_KEY = "startSec2min"
    }

    /**
     * 센서 한 대 (ESP32 하나 = 세탁기 하나). 연결 상태, 실시간 분석, CSV 기록을 따로 가짐.
     * id는 블루투스 주소라서 같은 센서를 다시 연결해도 같은 SensorUnit을 씀.
     */
    inner class SensorUnit(val id: String, name: String) {
        var name by mutableStateOf(name)
            internal set
        var status by mutableStateOf(LinkStatus.OFF)
            private set
        var doorOpen by mutableStateOf(false)
            private set
        var features by mutableStateOf(Features(0f, 0f, Motion.STILL))
            private set
        var phase by mutableStateOf(WashPhase.IDLE)
            private set
        var stillMillis by mutableLongStateOf(0L)
            private set
        /** 대기 중 진동이 이어진 시간(ms). startSec이 되면 세탁 중 */
        var startProgressMillis by mutableLongStateOf(0L)
            private set
        /** 최근 10초 흔들림 크기 (25Hz, 그래프용) */
        var graph by mutableStateOf(FloatArray(0))
            private set
        /** 마지막 탈수 감지 후 예상 종료 시각 (0이면 아직 모름) */
        var finishEta by mutableLongStateOf(0L)
            private set
        /** 받은 샘플 수 (연결 확인용) */
        var sampleCount by mutableLongStateOf(0L)
            private set

        // 기록
        var recordingFile by mutableStateOf<File?>(null)
            private set
        var recordingStartedAt by mutableLongStateOf(0L)
            private set
        var recordedRows by mutableIntStateOf(0)
            private set
        /** 지금 실제 상태 (사용자가 고르는 정답 라벨, 나중에 학습 데이터로 씀) */
        var label by mutableStateOf<TruthLabel?>(null)

        val isConnected: Boolean get() = status == LinkStatus.CONNECTED

        /** 이번 세탁에서 마지막 탈수를 이미 감지했는지 */
        val finalSpinDetected: Boolean get() = analyzer.finalSpinDetected

        internal val analyzer = VibrationAnalyzer(settings)
        private val graphBuffer = ArrayDeque<Float>()
        private var downsample = 0
        private var writer: BufferedWriter? = null // writerThread에서만 사용

        init {
            analyzer.listener = object : VibrationAnalyzer.Listener {
                override fun onWindow(features: Features) {
                    this@SensorUnit.features = features
                    stillMillis = analyzer.stillMillis
                    startProgressMillis = analyzer.startProgressMillis
                }

                override fun onPhaseChanged(phase: WashPhase, previous: WashPhase) {
                    this@SensorUnit.phase = phase
                    if (!phase.isActive) finishEta = 0L
                    when (phase) {
                        WashPhase.RUNNING -> {
                            finishEta = 0L
                            log("진동이 ${settings.startSec}초 이상 이어짐 → 세탁 중")
                            callbacks.onMessage("${this@SensorUnit.name}: 세탁 시작 감지 → 세탁 중")
                        }
                        WashPhase.FINAL_SPIN -> Unit // onFinalSpin에서 기록
                        WashPhase.DONE -> log("진동 멈춤 → 세탁 끝")
                        WashPhase.IDLE -> log("대기")
                    }
                    callbacks.onPhaseChanged(this@SensorUnit, phase, previous)
                }

                override fun onCollected() {
                    log("세탁이 끝난 뒤 문 열림 → 빨래 수거로 판단")
                    callbacks.onCollected(this@SensorUnit)
                }

                override fun onFinalSpin() {
                    val minutes = settings.finalSpinMinutesLeft
                    finishEta = System.currentTimeMillis() + minutes * 60_000L
                    log("강한 진동(10~18Hz) ${settings.finalSpinSec}초 이상 지속 → 마지막 탈수, 약 ${minutes}분 뒤 종료 예상")
                    callbacks.onFinalSpin(this@SensorUnit, minutes)
                }
            }
        }

        private fun log(text: String) = this@SensorHub.log("[$name] $text")

        internal fun updateStatus(s: LinkStatus, message: String?) {
            status = s
            message?.let { callbacks.onMessage(it) }
            when (s) {
                LinkStatus.CONNECTED -> {
                    log("센서 연결됨")
                    if (autoRecord) startRecording()
                }
                LinkStatus.OFF -> {
                    if (message != null) this@SensorHub.log(message) else log("연결 끊음")
                    stopRecording()
                }
                else -> Unit
            }
        }

        fun resetAnalysis() {
            analyzer.reset()
            phase = WashPhase.IDLE
            stillMillis = 0
            startProgressMillis = 0
            finishEta = 0L
            log("분석 초기화")
        }

        internal fun handlePacket(open: Boolean, samples: IntArray) {
            // 계속 기록할 때 파일이 너무 커지지 않게 1시간마다 새 파일로
            if (recordingFile != null && System.currentTimeMillis() - recordingStartedAt >= ROTATE_MILLIS) {
                stopRecording()
                startRecording()
            }
            if (open != doorOpen) log(if (open) "문 열림" else "문 닫힘")
            doorOpen = open
            analyzer.onDoor(open)

            val now = System.currentTimeMillis()
            val n = samples.size / 3
            val f = analyzer.lastFeatures
            val lines = if (recordingFile != null) StringBuilder() else null
            for (i in 0 until n) {
                val x = samples[i * 3]
                val y = samples[i * 3 + 1]
                val z = samples[i * 3 + 2]
                // 10ms 간격으로 들어온 샘플이라 시각을 거꾸로 계산
                val t = now - (n - 1 - i) * 10L
                val mag = analyzer.addSample(x, y, z, t)
                if (++downsample >= 4) {
                    downsample = 0
                    graphBuffer.addLast(mag)
                    while (graphBuffer.size > 250) graphBuffer.removeFirst()
                }
                lines?.append(t - recordingStartedAt)?.append(',')
                    ?.append(x)?.append(',')?.append(y)?.append(',')?.append(z)?.append(',')
                    ?.append(if (open) 1 else 0)?.append(',')
                    ?.append(String.format(Locale.US, "%.4f,%.1f", f.rmsG, f.domHz))?.append(',')
                    ?.append(f.motion.name)?.append(',')
                    ?.append(analyzer.phase.name)?.append(',')
                    ?.append(label?.name ?: "")?.append('\n')
            }
            sampleCount += n
            graph = graphBuffer.toFloatArray()
            if (lines != null) {
                recordedRows += n
                val text = lines.toString()
                writerThread.execute { writer?.write(text) }
            }
        }

        fun startRecording() {
            if (recordingFile != null) return
            val safeName = name.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(recordingsDir, "indis_${safeName}_$stamp.csv")
            recordingStartedAt = System.currentTimeMillis()
            recordedRows = 0
            recordingFile = file
            val s = settings
            val sensorName = name
            writerThread.execute {
                writer = file.bufferedWriter().apply {
                    write("# 인디스 진동 센서 기록 · 센서 $sensorName · 시작 ${Date(recordingStartedAt)} · 100Hz\n")
                    write("# 기준: 진동 ${s.tumbleRmsG}g, 시작 ${s.startSec}초, 종료 ${s.stillToDoneSec}초(마지막 탈수 후) / ${s.stillToDoneNoFinalSec}초\n")
                    write("t_ms,x_mV,y_mV,z_mV,door_open,rms_g,dom_hz,motion,phase,label\n")
                }
            }
            log("기록 시작: ${file.name}")
        }

        fun stopRecording() {
            val file = recordingFile ?: return
            recordingFile = null
            writerThread.execute {
                writer?.flush()
                writer?.close()
                writer = null
            }
            writerThread.execute {
                val list = listRecordings()
                main.post { recordings = list }
            }
            log("기록 저장: ${file.name} (${recordedRows}줄)")
        }
    }
}
