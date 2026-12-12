package com.indis.laundry

import androidx.compose.ui.graphics.Color
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** 2초 동안의 진동이 어떤 움직임인지 */
enum class Motion(val label: String) {
    STILL("정지"),
    TUMBLE("회전 (세탁·헹굼)"),
    SPIN("고속 회전 (탈수)"),
}

/** 세탁기 진행 단계 */
enum class WashPhase(val label: String, val color: Color) {
    IDLE("대기", Color(0xFF4B5563)),
    WASH("세탁", Color(0xFF1D4ED8)),
    RINSE("헹굼", Color(0xFF0E7490)),
    SPIN("탈수", Color(0xFFC2410C)),
    DONE("종료 · 수거 대기", Color(0xFF0F766E));

    val isActive: Boolean get() = this == WASH || this == RINSE || this == SPIN
}

/** 판단 기준 (센서 화면에서 바꿀 수 있음) */
data class AnalyzerSettings(
    /** 이 이상이면 '회전(세탁·헹굼)'으로 봄 (g) */
    val tumbleRmsG: Float = 0.05f,
    /** 이 이상이면 '탈수'로 봄 (g) */
    val spinRmsG: Float = 0.35f,
    /** 진동 주파수가 이 이상이고 회전 기준의 2배를 넘으면 '탈수'로 봄 (Hz) */
    val spinHz: Float = 8f,
    /** 세탁 중 이만큼 계속 멈춰 있으면 '종료'로 봄 (초) */
    val stillToDoneSec: Int = 60,
    /**
     * 마지막 탈수 판단 (실측 세탁 6회, 2026-12-12):
     * 마지막 탈수는 진동 주파수가 약 12~14Hz로 '일정하게' 유지되며 약 6분 동안 이어짐 (6회 중 5회).
     * 세탁·헹굼·중간 탈수에서도 이 주파수가 잠깐 나오지만 최대 36초를 넘지 않았음.
     * → 회전 기준의 2배 이상 + 주파수 finalSpinMinHz~finalSpinMaxHz 상태가 finalSpinSec 이상 계속되면 마지막 탈수.
     */
    val finalSpinSec: Int = 45,
    val finalSpinMinHz: Float = 10f,
    val finalSpinMaxHz: Float = 18f,
    /** 마지막 탈수를 감지한 뒤 세탁이 끝나기까지 남은 시간 예상 (분). 실측: 감지 후 약 5분 (6회 중 5회) */
    val finalSpinMinutesLeft: Int = 5,
)

/** 2초 창 하나의 분석 결과 */
data class Features(val rmsG: Float, val domHz: Float, val motion: Motion)

/**
 * ADXL335 값(mV)을 받아 진동 특징을 계산하고 세탁 단계를 추정.
 * - 100Hz로 들어오는 샘플을 2초(200개)씩 모아 0.5초마다 계산
 * - RMS: 각 축에서 평균(중력)을 뺀 흔들림의 크기 → 얼마나 세게 흔들리는지
 * - 주파수: 가장 많이 흔들리는 축의 주된 진동수 → 천천히 도는지(세탁) 빨리 도는지(탈수)
 */
class VibrationAnalyzer(var settings: AnalyzerSettings = AnalyzerSettings()) {

    interface Listener {
        fun onWindow(features: Features)
        fun onPhaseChanged(phase: WashPhase, previous: WashPhase)
        /** 종료 후 문이 열림 = 빨래를 꺼냄 */
        fun onCollected()
        /** 강한 진동이 finalSpinSec 이상 계속됨 = 마지막 탈수 시작, 곧 끝남 */
        fun onFinalSpin() {}
    }

    var listener: Listener? = null

    var phase = WashPhase.IDLE
        private set
    var lastFeatures = Features(0f, 0f, Motion.STILL)
        private set
    /** 진행 중인데 멈춰 있는 시간(ms). 이게 stillToDone을 넘으면 종료 */
    var stillMillis = 0L
        private set
    /** 이번 세탁에서 탈수가 몇 번 있었는지 */
    var spinCount = 0
        private set
    /** 이번 세탁에서 마지막 탈수를 이미 감지했는지 (알림을 한 번만 보내려고) */
    var finalSpinDetected = false
        private set
    /** 마지막 탈수 패턴(강한 진동 + 약 14Hz)이 이어지기 시작한 시각, 0이면 아님 */
    private var finalLikeSince = 0L
    /** 마지막 탈수 패턴이 잠깐 끊긴 횟수 (2초까지는 봐줌) */
    private var finalLikeMiss = 0

    private val windowSize = 200          // 2초
    private val step = 50                 // 0.5초마다
    private val sampleRate = 100f
    private val xs = FloatArray(windowSize)
    private val ys = FloatArray(windowSize)
    private val zs = FloatArray(windowSize)
    private var filled = 0
    private var head = 0
    private var sinceLast = 0

    private var candidate = Motion.STILL
    private var candidateCount = 0
    private var motion = Motion.STILL
    private var stillSince = 0L
    private var lastDoorOpen = false

    // 그래프용: 중력을 뺀 흔들림 크기 (천천히 따라가는 평균 기준)
    private var meanX = Float.NaN
    private var meanY = 0f
    private var meanZ = 0f

    /** 샘플 하나 추가. 반환값: 그래프용 흔들림 크기(g) */
    fun addSample(xMv: Int, yMv: Int, zMv: Int, nowMillis: Long): Float {
        val x = xMv / MV_PER_G
        val y = yMv / MV_PER_G
        val z = zMv / MV_PER_G
        xs[head] = x; ys[head] = y; zs[head] = z
        head = (head + 1) % windowSize
        if (filled < windowSize) filled++
        sinceLast++
        if (filled == windowSize && sinceLast >= step) {
            sinceLast = 0
            analyze(nowMillis)
        }

        if (meanX.isNaN()) {
            meanX = x; meanY = y; meanZ = z
        }
        meanX += (x - meanX) * 0.02f
        meanY += (y - meanY) * 0.02f
        meanZ += (z - meanZ) * 0.02f
        val dx = x - meanX
        val dy = y - meanY
        val dz = z - meanZ
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** 문 상태 (패킷마다) */
    fun onDoor(open: Boolean) {
        if (open && !lastDoorOpen && phase == WashPhase.DONE) {
            setPhase(WashPhase.IDLE)
            listener?.onCollected()
        }
        lastDoorOpen = open
    }

    /** 처음 상태로 */
    fun reset() {
        filled = 0; head = 0; sinceLast = 0
        candidate = Motion.STILL; candidateCount = 0; motion = Motion.STILL
        stillMillis = 0; spinCount = 0; meanX = Float.NaN
        finalSpinDetected = false; finalLikeSince = 0L; finalLikeMiss = 0
        phase = WashPhase.IDLE
    }

    private fun analyze(now: Long) {
        // 1) 축마다 평균(중력) 빼고 분산
        var mx = 0f; var my = 0f; var mz = 0f
        for (i in 0 until windowSize) { mx += xs[i]; my += ys[i]; mz += zs[i] }
        mx /= windowSize; my /= windowSize; mz /= windowSize
        var vx = 0f; var vy = 0f; var vz = 0f
        for (i in 0 until windowSize) {
            val a = xs[i] - mx; val b = ys[i] - my; val c = zs[i] - mz
            vx += a * a; vy += b * b; vz += c * c
        }
        vx /= windowSize; vy /= windowSize; vz /= windowSize
        val rms = sqrt(vx + vy + vz)

        // 2) 가장 크게 흔들리는 축의 주된 진동수 (0.5~25Hz를 0.5Hz 간격으로 DFT)
        val (axis, mean) = when {
            vx >= vy && vx >= vz -> xs to mx
            vy >= vz -> ys to my
            else -> zs to mz
        }
        var bestHz = 0f
        var bestPower = 0.0
        var f = 0.5f
        while (f <= 25f) {
            var re = 0.0; var im = 0.0
            val w = 2 * PI * f / sampleRate
            for (i in 0 until windowSize) {
                // 원형 버퍼라 시간 순서대로 읽기
                val v = (axis[(head + i) % windowSize] - mean).toDouble()
                re += v * cos(w * i)
                im -= v * sin(w * i)
            }
            val p = hypot(re, im)
            if (p > bestPower) { bestPower = p; bestHz = f }
            f += 0.5f
        }

        // 3) 움직임 판단
        val s = settings
        val raw = when {
            rms < s.tumbleRmsG -> Motion.STILL
            rms >= s.spinRmsG || (bestHz >= s.spinHz && rms >= s.tumbleRmsG * 2) -> Motion.SPIN
            else -> Motion.TUMBLE
        }
        // 1.5초(3번) 연속 같아야 바뀜
        if (raw == candidate) candidateCount++ else { candidate = raw; candidateCount = 1 }
        if (candidateCount >= 3 && motion != candidate) {
            motion = candidate
            if (motion == Motion.STILL) stillSince = now
        }

        val features = Features(rms, if (rms < s.tumbleRmsG) 0f else bestHz, motion)
        lastFeatures = features
        updatePhase(now)
        checkFinalSpin(now, rms, bestHz)
        listener?.onWindow(features)
    }

    private fun updatePhase(now: Long) {
        stillMillis = if (motion == Motion.STILL && phase.isActive) now - stillSince else 0L
        when (phase) {
            WashPhase.IDLE, WashPhase.DONE -> when (motion) {
                Motion.TUMBLE -> { spinCount = 0; finalSpinDetected = false; setPhase(WashPhase.WASH) }
                Motion.SPIN -> { spinCount = 1; finalSpinDetected = false; setPhase(WashPhase.SPIN) }
                Motion.STILL -> Unit
            }
            WashPhase.WASH, WashPhase.RINSE -> when (motion) {
                Motion.SPIN -> { spinCount++; setPhase(WashPhase.SPIN) }
                Motion.STILL -> if (stillMillis >= settings.stillToDoneSec * 1000L) setPhase(WashPhase.DONE)
                Motion.TUMBLE -> Unit
            }
            WashPhase.SPIN -> when (motion) {
                Motion.TUMBLE -> setPhase(WashPhase.RINSE)
                Motion.STILL -> if (stillMillis >= settings.stillToDoneSec * 1000L) setPhase(WashPhase.DONE)
                Motion.SPIN -> Unit
            }
        }
    }

    /** 강한 진동 + 약 14Hz가 충분히 오래 이어지면 마지막 탈수로 판단 (세탁 한 번에 한 번만) */
    private fun checkFinalSpin(now: Long, rms: Float, hz: Float) {
        val s = settings
        val finalLike = rms >= s.tumbleRmsG * 2 && hz >= s.finalSpinMinHz && hz <= s.finalSpinMaxHz
        if (finalLike) {
            finalLikeMiss = 0
            if (finalLikeSince == 0L) finalLikeSince = now
        } else if (finalLikeSince != 0L && ++finalLikeMiss > 4) {  // 0.5초 간격 × 4 = 2초 넘게 끊기면 처음부터
            finalLikeSince = 0L
            finalLikeMiss = 0
        }
        if (finalSpinDetected || !phase.isActive || finalLikeSince == 0L) return
        if (now - finalLikeSince >= s.finalSpinSec * 1000L) {
            finalSpinDetected = true
            listener?.onFinalSpin()
        }
    }

    private fun setPhase(next: WashPhase) {
        if (next == phase) return
        val prev = phase
        phase = next
        if (!next.isActive) stillMillis = 0
        listener?.onPhaseChanged(next, prev)
    }

    companion object {
        /** ADXL335를 3.3V로 쓰면 1g ≈ 330mV */
        const val MV_PER_G = 330f
    }
}
