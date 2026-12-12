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
 * 화면이 바뀌어도 연결이 유지되도록 LaundryStore가 하나만 들고 있음.
 */
class SensorHub(context: Context, private val callbacks: Callbacks) {

    interface Callbacks {
        fun onPhaseChanged(phase: WashPhase, previous: WashPhase)
        fun onCollected()
        fun onMessage(text: String)
        /** 마지막 탈수 감지 → 약 minutesLeft분 뒤 종료 예상 */
        fun onFinalSpin(minutesLeft: Int) {}
    }

    private val prefs = context.getSharedPreferences("indis_sensor", Context.MODE_PRIVATE)
    private val recordingsDir = File(context.filesDir, "recordings").apply { mkdirs() }

    // ---------- 화면에 보여줄 상태 ----------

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
    var events by mutableStateOf(listOf<SensorEvent>())
        private set
    var settings by mutableStateOf(loadSettings())
        private set
    /** 마지막 탈수 감지 후 예상 종료 시각 (0이면 아직 모름) */
    var finishEta by mutableLongStateOf(0L)
        private set
    /** 연결되어 있는 동안 진동을 계속 저장할지 (1시간마다 새 파일) */
    var autoRecord by mutableStateOf(prefs.getBoolean("autoRecord", true))
        private set
    /** 받은 샘플 수 (연결 확인용) */
    var sampleCount by mutableLongStateOf(0L)
        private set

    // ---------- 기록 ----------

    var recordingFile by mutableStateOf<File?>(null)
        private set
    var recordingStartedAt by mutableLongStateOf(0L)
        private set
    var recordedRows by mutableIntStateOf(0)
        private set
    /** 지금 실제 상태 (사용자가 고르는 정답 라벨, 나중에 학습 데이터로 씀) */
    var label by mutableStateOf<TruthLabel?>(null)
    var recordings by mutableStateOf(listRecordings())
        private set

    private val main = Handler(Looper.getMainLooper())
    private val writerThread = Executors.newSingleThreadExecutor()
    private var writer: BufferedWriter? = null // writerThread에서만 사용

    private val analyzer = VibrationAnalyzer(settings)
    private val graphBuffer = ArrayDeque<Float>()
    private var downsample = 0

    private val link = SensorLink(context, object : SensorLink.Listener {
        override fun onStatus(status: LinkStatus, message: String?) {
            this@SensorHub.status = status
            message?.let { callbacks.onMessage(it) }
            when (status) {
                LinkStatus.CONNECTED -> {
                    log("센서 연결됨")
                    if (autoRecord) startRecording()
                }
                LinkStatus.OFF -> {
                    if (message != null) log(message)
                    stopRecording()
                }
                else -> Unit
            }
        }

        override fun onPacket(doorOpen: Boolean, samples: IntArray) = handlePacket(doorOpen, samples)
    })

    init {
        analyzer.listener = object : VibrationAnalyzer.Listener {
            override fun onWindow(features: Features) {
                this@SensorHub.features = features
                stillMillis = analyzer.stillMillis
                startProgressMillis = analyzer.startProgressMillis
            }

            override fun onPhaseChanged(phase: WashPhase, previous: WashPhase) {
                this@SensorHub.phase = phase
                if (!phase.isActive) finishEta = 0L
                when (phase) {
                    WashPhase.RUNNING -> {
                        finishEta = 0L
                        log("진동이 ${settings.startSec}초 이상 이어짐 → 세탁 중")
                        callbacks.onMessage("세탁 시작 감지 → 세탁 중")
                    }
                    WashPhase.FINAL_SPIN -> Unit // onFinalSpin에서 기록
                    WashPhase.DONE -> log("진동 멈춤 → 세탁 끝")
                    WashPhase.IDLE -> log("대기")
                }
                callbacks.onPhaseChanged(phase, previous)
            }

            override fun onCollected() {
                log("종료 후 문 열림 → 빨래 수거로 판단")
                callbacks.onCollected()
            }

            override fun onFinalSpin() {
                val minutes = settings.finalSpinMinutesLeft
                finishEta = System.currentTimeMillis() + minutes * 60_000L
                log("강한 진동(약 14Hz) ${settings.finalSpinSec}초 이상 지속 → 마지막 탈수, 약 ${minutes}분 뒤 종료 예상")
                callbacks.onFinalSpin(minutes)
            }
        }
    }

    val isConnected: Boolean get() = status == LinkStatus.CONNECTED

    fun isBluetoothOn() = link.isBluetoothOn()

    /** 이번 세탁에서 마지막 탈수를 이미 감지했는지 */
    val finalSpinDetected: Boolean get() = analyzer.finalSpinDetected

    fun connect() = link.start()

    fun disconnect() = link.stop()

    fun resetAnalysis() {
        analyzer.reset()
        phase = WashPhase.IDLE
        stillMillis = 0
        log("분석 초기화")
    }

    fun changeAutoRecord(on: Boolean) {
        autoRecord = on
        prefs.edit().putBoolean("autoRecord", on).apply()
        if (on && isConnected) startRecording()
    }

    // ---------- 판단 기준 ----------

    fun updateSettings(s: AnalyzerSettings) {
        settings = s
        analyzer.settings = s
        prefs.edit()
            .putFloat("tumble", s.tumbleRmsG)
            .putFloat("spin", s.spinRmsG)
            .putFloat("spinHz", s.spinHz)
            .putInt("stillToDone", s.stillToDoneSec)
            .putInt("stillToDoneNoFinal", s.stillToDoneNoFinalSec)
            .putInt("startSec", s.startSec)
            .apply()
    }

    /** 세탁기가 멈춰 있을 때 누르면, 지금 잡음의 3배를 '진동 있음' 기준으로 잡음 */
    fun calibrateStill() {
        val noise = features.rmsG
        val tumble = (noise * 3f).coerceIn(0.02f, 0.3f)
        val spin = maxOf(settings.spinRmsG, tumble * 4f)
        updateSettings(settings.copy(tumbleRmsG = tumble, spinRmsG = spin))
        callbacks.onMessage(
            String.format(Locale.US, "보정 완료: 진동 기준 %.3fg", tumble),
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
            startSec = prefs.getInt("startSec", d.startSec),
        )
    }

    // ---------- 데이터 처리 ----------

    private fun handlePacket(open: Boolean, samples: IntArray) {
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

    // ---------- CSV 기록 ----------

    fun startRecording() {
        if (recordingFile != null) return
        val name = "indis_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".csv"
        val file = File(recordingsDir, name)
        recordingStartedAt = System.currentTimeMillis()
        recordedRows = 0
        recordingFile = file
        writerThread.execute {
            writer = file.bufferedWriter().apply {
                write("# 인디스 진동 센서 기록 · 시작 ${Date(recordingStartedAt)} · 100Hz\n")
                write("# 기준: 진동 ${settings.tumbleRmsG}g, 시작 ${settings.startSec}초, 종료 ${settings.stillToDoneSec}초(마지막 탈수 후) / ${settings.stillToDoneNoFinalSec}초\n")
                write("t_ms,x_mV,y_mV,z_mV,door_open,rms_g,dom_hz,motion,phase,label\n")
            }
        }
        log("기록 시작: $name")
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

    fun deleteRecording(file: File) {
        if (file == recordingFile) return
        file.delete()
        recordings = listRecordings()
    }

    private fun listRecordings(): List<File> =
        recordingsDir.listFiles { f -> f.extension == "csv" }?.sortedByDescending { it.lastModified() }.orEmpty()

    private companion object {
        const val ROTATE_MILLIS = 60 * 60_000L
    }

    private fun log(text: String) {
        events = (listOf(SensorEvent(System.currentTimeMillis(), text)) + events).take(30)
    }
}
