import SwiftUI

/// 2초 동안의 진동이 어떤 움직임인지
enum Motion: String {
    case still
    case tumble
    case spin

    var label: String {
        switch self {
        case .still: return "정지"
        case .tumble: return "회전 (세탁·헹굼)"
        case .spin: return "고속 회전 (탈수)"
        }
    }
}

/// 세탁기 진행 단계
enum WashPhase: String, CaseIterable {
    case idle
    case wash
    case rinse
    case spin
    case done

    var label: String {
        switch self {
        case .idle: return "대기"
        case .wash: return "세탁"
        case .rinse: return "헹굼"
        case .spin: return "탈수"
        case .done: return "종료 · 수거 대기"
        }
    }

    var color: Color {
        switch self {
        case .idle: return Color(hex: 0x4B5563)
        case .wash: return Color(hex: 0x1D4ED8)
        case .rinse: return Color(hex: 0x0E7490)
        case .spin: return Color(hex: 0xC2410C)
        case .done: return Color(hex: 0x0F766E)
        }
    }

    var isActive: Bool { self == .wash || self == .rinse || self == .spin }
}

/// 판단 기준 (센서 화면에서 바꿀 수 있음)
struct AnalyzerSettings: Equatable {
    /// 이 이상이면 '회전(세탁·헹굼)'으로 봄 (g)
    var tumbleRmsG: Double = 0.05
    /// 이 이상이면 '탈수'로 봄 (g)
    var spinRmsG: Double = 0.35
    /// 진동 주파수가 이 이상이고 회전 기준의 2배를 넘으면 '탈수'로 봄 (Hz)
    var spinHz: Double = 8
    /// 세탁 중 이만큼 계속 멈춰 있으면 '종료'로 봄 (초)
    var stillToDoneSec: Int = 60
    /// 마지막 탈수 판단 (실측 세탁 6회, 2026-12-12):
    /// 마지막 탈수는 진동 주파수가 약 12~14Hz로 '일정하게' 유지되며 약 6분 동안 이어짐 (6회 중 5회).
    /// 세탁·헹굼·중간 탈수에서도 이 주파수가 잠깐 나오지만 최대 36초를 넘지 않았음.
    /// → 회전 기준의 2배 이상 + 주파수 finalSpinMinHz~finalSpinMaxHz 상태가 finalSpinSec 이상 계속되면 마지막 탈수.
    var finalSpinSec: Int = 45
    var finalSpinMinHz: Double = 10
    var finalSpinMaxHz: Double = 18
    /// 마지막 탈수를 감지한 뒤 세탁이 끝나기까지 남은 시간 예상 (분). 실측: 감지 후 약 5분 (6회 중 5회)
    var finalSpinMinutesLeft: Int = 5
}

/// 2초 창 하나의 분석 결과
struct VibrationFeatures: Equatable {
    var rmsG: Double = 0
    var domHz: Double = 0
    var motion: Motion = .still
}

/// ADXL335 값(mV)을 받아 진동 특징을 계산하고 세탁 단계를 추정 (안드로이드 VibrationAnalyzer.kt와 같은 로직).
/// - 100Hz로 들어오는 샘플을 2초(200개)씩 모아 0.5초마다 계산
/// - RMS: 각 축에서 평균(중력)을 뺀 흔들림의 크기 → 얼마나 세게 흔들리는지
/// - 주파수: 가장 많이 흔들리는 축의 주된 진동수 → 천천히 도는지(세탁) 빨리 도는지(탈수)
final class VibrationAnalyzer {
    /// ADXL335를 3.3V로 쓰면 1g ≈ 330mV
    static let mvPerG = 330.0

    var settings: AnalyzerSettings

    var onWindow: ((VibrationFeatures) -> Void)?
    var onPhaseChanged: ((WashPhase, WashPhase) -> Void)?
    /// 종료 후 문이 열림 = 빨래를 꺼냄
    var onCollected: (() -> Void)?
    /// 강한 진동이 finalSpinSec 이상 계속됨 = 마지막 탈수 시작, 곧 끝남
    var onFinalSpin: (() -> Void)?

    private(set) var phase: WashPhase = .idle
    private(set) var lastFeatures = VibrationFeatures()
    /// 진행 중인데 멈춰 있는 시간(초). 이게 stillToDone을 넘으면 종료
    private(set) var stillSeconds: TimeInterval = 0
    /// 이번 세탁에서 탈수가 몇 번 있었는지
    private(set) var spinCount = 0
    /// 이번 세탁에서 마지막 탈수를 이미 감지했는지 (알림을 한 번만 보내려고)
    private(set) var finalSpinDetected = false

    private let windowSize = 200   // 2초
    private let step = 50          // 0.5초마다
    private let sampleRate = 100.0
    private var xs: [Double]
    private var ys: [Double]
    private var zs: [Double]
    private var filled = 0
    private var head = 0
    private var sinceLast = 0

    private var candidate: Motion = .still
    private var candidateCount = 0
    private var motion: Motion = .still
    private var stillSince = Date()
    private var lastDoorOpen = false
    /// 마지막 탈수 패턴(강한 진동 + 약 14Hz)이 이어지기 시작한 시각
    private var finalLikeSince: Date?
    /// 마지막 탈수 패턴이 잠깐 끊긴 횟수 (2초까지는 봐줌)
    private var finalLikeMiss = 0

    // 그래프용: 중력을 뺀 흔들림 크기 (천천히 따라가는 평균 기준)
    private var meanX: Double?
    private var meanY = 0.0
    private var meanZ = 0.0

    init(settings: AnalyzerSettings = AnalyzerSettings()) {
        self.settings = settings
        xs = Array(repeating: 0, count: windowSize)
        ys = Array(repeating: 0, count: windowSize)
        zs = Array(repeating: 0, count: windowSize)
    }

    /// 샘플 하나 추가. 반환값: 그래프용 흔들림 크기(g)
    @discardableResult
    func addSample(xMv: Int, yMv: Int, zMv: Int, at now: Date) -> Double {
        let x = Double(xMv) / Self.mvPerG
        let y = Double(yMv) / Self.mvPerG
        let z = Double(zMv) / Self.mvPerG
        xs[head] = x; ys[head] = y; zs[head] = z
        head = (head + 1) % windowSize
        if filled < windowSize { filled += 1 }
        sinceLast += 1
        if filled == windowSize && sinceLast >= step {
            sinceLast = 0
            analyze(now)
        }

        if meanX == nil { meanX = x; meanY = y; meanZ = z }
        meanX! += (x - meanX!) * 0.02
        meanY += (y - meanY) * 0.02
        meanZ += (z - meanZ) * 0.02
        let dx = x - meanX!, dy = y - meanY, dz = z - meanZ
        return (dx * dx + dy * dy + dz * dz).squareRoot()
    }

    /// 문 상태 (패킷마다)
    func onDoor(open: Bool) {
        if open && !lastDoorOpen && phase == .done {
            setPhase(.idle)
            onCollected?()
        }
        lastDoorOpen = open
    }

    /// 처음 상태로
    func reset() {
        filled = 0; head = 0; sinceLast = 0
        candidate = .still; candidateCount = 0; motion = .still
        stillSeconds = 0; spinCount = 0; meanX = nil
        finalSpinDetected = false; finalLikeSince = nil; finalLikeMiss = 0
        phase = .idle
    }

    private func analyze(_ now: Date) {
        let n = Double(windowSize)
        // 1) 축마다 평균(중력) 빼고 분산
        let mx = xs.reduce(0, +) / n
        let my = ys.reduce(0, +) / n
        let mz = zs.reduce(0, +) / n
        var vx = 0.0, vy = 0.0, vz = 0.0
        for i in 0..<windowSize {
            let a = xs[i] - mx, b = ys[i] - my, c = zs[i] - mz
            vx += a * a; vy += b * b; vz += c * c
        }
        vx /= n; vy /= n; vz /= n
        let rms = (vx + vy + vz).squareRoot()

        // 2) 가장 크게 흔들리는 축의 주된 진동수 (0.5~25Hz를 0.5Hz 간격으로 DFT)
        let axis: [Double]
        let mean: Double
        if vx >= vy && vx >= vz { axis = xs; mean = mx } else if vy >= vz { axis = ys; mean = my } else { axis = zs; mean = mz }
        var bestHz = 0.0
        var bestPower = 0.0
        var f = 0.5
        while f <= 25 {
            var re = 0.0, im = 0.0
            let w = 2 * Double.pi * f / sampleRate
            for i in 0..<windowSize {
                // 원형 버퍼라 시간 순서대로 읽기
                let v = axis[(head + i) % windowSize] - mean
                re += v * cos(w * Double(i))
                im -= v * sin(w * Double(i))
            }
            let p = (re * re + im * im).squareRoot()
            if p > bestPower { bestPower = p; bestHz = f }
            f += 0.5
        }

        // 3) 움직임 판단
        let s = settings
        let raw: Motion
        if rms < s.tumbleRmsG {
            raw = .still
        } else if rms >= s.spinRmsG || (bestHz >= s.spinHz && rms >= s.tumbleRmsG * 2) {
            raw = .spin
        } else {
            raw = .tumble
        }
        // 1.5초(3번) 연속 같아야 바뀜
        if raw == candidate { candidateCount += 1 } else { candidate = raw; candidateCount = 1 }
        if candidateCount >= 3 && motion != candidate {
            motion = candidate
            if motion == .still { stillSince = now }
        }

        let features = VibrationFeatures(rmsG: rms, domHz: rms < s.tumbleRmsG ? 0 : bestHz, motion: motion)
        lastFeatures = features
        updatePhase(now)
        checkFinalSpin(now, rms: rms, hz: bestHz)
        onWindow?(features)
    }

    private func updatePhase(_ now: Date) {
        stillSeconds = (motion == .still && phase.isActive) ? now.timeIntervalSince(stillSince) : 0
        let doneAfter = TimeInterval(settings.stillToDoneSec)
        switch phase {
        case .idle, .done:
            switch motion {
            case .tumble: spinCount = 0; finalSpinDetected = false; setPhase(.wash)
            case .spin: spinCount = 1; finalSpinDetected = false; setPhase(.spin)
            case .still: break
            }
        case .wash, .rinse:
            switch motion {
            case .spin: spinCount += 1; setPhase(.spin)
            case .still: if stillSeconds >= doneAfter { setPhase(.done) }
            case .tumble: break
            }
        case .spin:
            switch motion {
            case .tumble: setPhase(.rinse)
            case .still: if stillSeconds >= doneAfter { setPhase(.done) }
            case .spin: break
            }
        }
    }

    /// 강한 진동 + 약 14Hz가 충분히 오래 이어지면 마지막 탈수로 판단 (세탁 한 번에 한 번만)
    private func checkFinalSpin(_ now: Date, rms: Double, hz: Double) {
        let s = settings
        let finalLike = rms >= s.tumbleRmsG * 2 && hz >= s.finalSpinMinHz && hz <= s.finalSpinMaxHz
        if finalLike {
            finalLikeMiss = 0
            if finalLikeSince == nil { finalLikeSince = now }
        } else if finalLikeSince != nil {
            finalLikeMiss += 1
            if finalLikeMiss > 4 {  // 0.5초 간격 × 4 = 2초 넘게 끊기면 처음부터
                finalLikeSince = nil
                finalLikeMiss = 0
            }
        }
        guard !finalSpinDetected, phase.isActive, let since = finalLikeSince else { return }
        if now.timeIntervalSince(since) >= TimeInterval(s.finalSpinSec) {
            finalSpinDetected = true
            onFinalSpin?()
        }
    }

    private func setPhase(_ next: WashPhase) {
        guard next != phase else { return }
        let prev = phase
        phase = next
        if !next.isActive { stillSeconds = 0 }
        onPhaseChanged?(next, prev)
    }
}
