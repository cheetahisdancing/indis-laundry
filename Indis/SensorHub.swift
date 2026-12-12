import Foundation
import Observation

/// 센서 기록 한 줄 (화면의 이벤트 목록)
struct SensorEvent: Identifiable {
    let id = UUID()
    let time: Date
    let text: String
}

/// 저장된 CSV 기록 파일
struct RecordingFile: Identifiable, Hashable {
    let url: URL
    let date: Date
    let bytes: Int
    var id: URL { url }
    var name: String { url.lastPathComponent }
}

/// 진동 센서 전체 담당: 블루투스 연결 + 실시간 분석 + CSV 기록 (안드로이드 SensorHub.kt와 같은 역할).
/// 화면이 바뀌어도 연결이 유지되도록 LaundryStore가 하나만 들고 있음.
@Observable
final class SensorHub {
    // MARK: - 바깥으로 알리는 일 (LaundryStore가 채움)

    @ObservationIgnored var onPhaseChanged: ((WashPhase, WashPhase) -> Void)?
    @ObservationIgnored var onCollected: (() -> Void)?
    @ObservationIgnored var onMessage: ((String) -> Void)?
    /// 마지막 탈수 감지 → 약 N분 뒤 종료 예상
    @ObservationIgnored var onFinalSpin: ((Int) -> Void)?

    // MARK: - 화면에 보여줄 상태

    private(set) var status: LinkStatus = .off
    private(set) var doorOpen = false
    private(set) var features = VibrationFeatures()
    private(set) var phase: WashPhase = .idle
    private(set) var stillSeconds: TimeInterval = 0
    /// 대기 중 진동이 이어진 시간(초). startSec이 되면 세탁 중
    private(set) var startProgressSeconds: TimeInterval = 0
    /// 최근 10초 흔들림 크기 (25Hz, 그래프용)
    private(set) var graph: [Double] = []
    private(set) var events: [SensorEvent] = []
    private(set) var settings: AnalyzerSettings
    /// 받은 샘플 수 (연결 확인용)
    private(set) var sampleCount = 0
    /// 마지막 탈수 감지 후 예상 종료 시각
    private(set) var finishETA: Date?

    // MARK: - 기록

    private(set) var recordingURL: URL?
    private(set) var recordingStartedAt = Date()
    private(set) var recordedRows = 0
    /// 지금 실제 상태 (사용자가 고르는 정답 라벨, 나중에 학습 데이터로 씀)
    var label: TruthLabel?
    /// 연결되어 있는 동안 진동을 계속 저장할지 (1시간마다 새 파일)
    private(set) var autoRecord: Bool
    private(set) var recordings: [RecordingFile] = []

    @ObservationIgnored private let analyzer: VibrationAnalyzer
    @ObservationIgnored private let link = SensorLink()
    @ObservationIgnored private let writeQueue = DispatchQueue(label: "indis.sensor.writer")
    @ObservationIgnored private var fileHandle: FileHandle?   // writeQueue에서만 사용
    @ObservationIgnored private var graphBuffer: [Double] = []
    @ObservationIgnored private var downsample = 0
    @ObservationIgnored private let defaults = UserDefaults.standard
    @ObservationIgnored private let recordingsDir: URL

    private static let rotateSeconds: TimeInterval = 60 * 60

    var isConnected: Bool { status == .connected }
    var finalSpinDetected: Bool { analyzer.finalSpinDetected }

    init() {
        let d = UserDefaults.standard
        let base = AnalyzerSettings()
        let loaded = AnalyzerSettings(
            tumbleRmsG: d.object(forKey: "sensor.tumble") as? Double ?? base.tumbleRmsG,
            spinRmsG: d.object(forKey: "sensor.spin") as? Double ?? base.spinRmsG,
            spinHz: d.object(forKey: "sensor.spinHz") as? Double ?? base.spinHz,
            startSec: d.object(forKey: "sensor.startSec") as? Int ?? base.startSec,
            stillToDoneSec: d.object(forKey: "sensor.stillToDone") as? Int ?? base.stillToDoneSec,
            stillToDoneNoFinalSec: d.object(forKey: "sensor.stillToDoneNoFinal") as? Int ?? base.stillToDoneNoFinalSec
        )
        settings = loaded
        autoRecord = d.object(forKey: "sensor.autoRecord") as? Bool ?? true
        analyzer = VibrationAnalyzer(settings: loaded)

        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        recordingsDir = docs.appendingPathComponent("recordings", isDirectory: true)
        try? FileManager.default.createDirectory(at: recordingsDir, withIntermediateDirectories: true)
        recordings = listRecordings()

        link.onStatus = { [weak self] status, message in self?.handleStatus(status, message) }
        link.onPacket = { [weak self] door, samples in self?.handlePacket(door: door, samples: samples) }

        analyzer.onWindow = { [weak self] f in
            guard let self else { return }
            self.features = f
            self.stillSeconds = self.analyzer.stillSeconds
            self.startProgressSeconds = self.analyzer.startProgressSeconds
        }
        analyzer.onPhaseChanged = { [weak self] phase, previous in
            guard let self else { return }
            self.phase = phase
            if !phase.isActive { self.finishETA = nil }
            switch phase {
            case .running:
                self.finishETA = nil
                self.log("진동이 \(self.settings.startSec)초 이상 이어짐 → 세탁 중")
                self.onMessage?("세탁 시작 감지 → 세탁 중")
            case .finalSpin: break // onFinalSpin에서 기록
            case .done: self.log("진동 멈춤 → 세탁 끝")
            case .idle: self.log("대기")
            }
            self.onPhaseChanged?(phase, previous)
        }
        analyzer.onCollected = { [weak self] in
            self?.log("종료 후 문 열림 → 빨래 수거로 판단")
            self?.onCollected?()
        }
        analyzer.onFinalSpin = { [weak self] in
            guard let self else { return }
            let minutes = self.settings.finalSpinMinutesLeft
            self.finishETA = Date().addingTimeInterval(Double(minutes) * 60)
            self.log("강한 진동(약 14Hz) \(self.settings.finalSpinSec)초 이상 지속 → 마지막 탈수, 약 \(minutes)분 뒤 종료 예상")
            self.onFinalSpin?(minutes)
        }
    }

    // MARK: - 연결

    func connect() { link.start() }

    func disconnect() { link.stop() }

    func resetAnalysis() {
        analyzer.reset()
        phase = .idle
        stillSeconds = 0
        startProgressSeconds = 0
        finishETA = nil
        log("분석 초기화")
    }

    private func handleStatus(_ status: LinkStatus, _ message: String?) {
        self.status = status
        if let message { onMessage?(message) }
        switch status {
        case .connected:
            log("센서 연결됨")
            if autoRecord { startRecording() }
        case .off:
            if let message { log(message) }
            stopRecording()
        default:
            break
        }
    }

    // MARK: - 판단 기준

    func updateSettings(_ s: AnalyzerSettings) {
        settings = s
        analyzer.settings = s
        defaults.set(s.tumbleRmsG, forKey: "sensor.tumble")
        defaults.set(s.spinRmsG, forKey: "sensor.spin")
        defaults.set(s.spinHz, forKey: "sensor.spinHz")
        defaults.set(s.stillToDoneSec, forKey: "sensor.stillToDone")
        defaults.set(s.stillToDoneNoFinalSec, forKey: "sensor.stillToDoneNoFinal")
        defaults.set(s.startSec, forKey: "sensor.startSec")
    }

    /// 세탁기가 멈춰 있을 때 누르면, 지금 잡음의 3배를 '진동 있음' 기준으로 잡음
    func calibrateStill() {
        let tumble = min(max(features.rmsG * 3, 0.02), 0.3)
        var s = settings
        s.tumbleRmsG = tumble
        s.spinRmsG = max(s.spinRmsG, tumble * 4)
        updateSettings(s)
        onMessage?(String(format: "보정 완료: 진동 기준 %.3fg", s.tumbleRmsG))
    }

    func setAutoRecord(_ on: Bool) {
        autoRecord = on
        defaults.set(on, forKey: "sensor.autoRecord")
        if on && isConnected { startRecording() }
    }

    // MARK: - 데이터 처리

    private func handlePacket(door open: Bool, samples: [Int]) {
        // 계속 기록할 때 파일이 너무 커지지 않게 1시간마다 새 파일로
        if recordingURL != nil && Date().timeIntervalSince(recordingStartedAt) >= Self.rotateSeconds {
            stopRecording()
            startRecording()
        }

        if open != doorOpen { log(open ? "문 열림" : "문 닫힘") }
        doorOpen = open
        analyzer.onDoor(open: open)

        let now = Date()
        let n = samples.count / 3
        let f = analyzer.lastFeatures
        var lines = recordingURL != nil ? "" : nil
        for i in 0..<n {
            let x = samples[i * 3], y = samples[i * 3 + 1], z = samples[i * 3 + 2]
            // 10ms 간격으로 들어온 샘플이라 시각을 거꾸로 계산
            let t = now.addingTimeInterval(-Double(n - 1 - i) * 0.01)
            let mag = analyzer.addSample(xMv: x, yMv: y, zMv: z, at: t)
            downsample += 1
            if downsample >= 4 {
                downsample = 0
                graphBuffer.append(mag)
                if graphBuffer.count > 250 { graphBuffer.removeFirst(graphBuffer.count - 250) }
            }
            if lines != nil {
                let ms = Int(t.timeIntervalSince(recordingStartedAt) * 1000)
                lines! += "\(ms),\(x),\(y),\(z),\(open ? 1 : 0),"
                lines! += String(format: "%.4f,%.1f,", f.rmsG, f.domHz)
                lines! += "\(f.motion.rawValue.uppercased()),\(analyzer.phase.rawValue.uppercased()),\(label?.rawValue.uppercased() ?? "")\n"
            }
        }
        sampleCount += n
        graph = graphBuffer
        if let lines {
            recordedRows += n
            let data = Data(lines.utf8)
            writeQueue.async { [weak self] in self?.fileHandle?.write(data) }
        }
    }

    // MARK: - CSV 기록

    func startRecording() {
        guard recordingURL == nil else { return }
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyyMMdd_HHmmss"
        formatter.locale = Locale(identifier: "en_US_POSIX")
        let start = Date()
        let url = recordingsDir.appendingPathComponent("indis_\(formatter.string(from: start)).csv")
        recordingStartedAt = start
        recordedRows = 0
        recordingURL = url
        let s = settings
        let header = "# 인디스 진동 센서 기록 · 시작 \(start) · 100Hz\n"
            + "# 기준: 진동 \(s.tumbleRmsG)g, 시작 \(s.startSec)초, 종료 \(s.stillToDoneSec)초(마지막 탈수 후) / \(s.stillToDoneNoFinalSec)초\n"
            + "t_ms,x_mV,y_mV,z_mV,door_open,rms_g,dom_hz,motion,phase,label\n"
        writeQueue.async { [weak self] in
            FileManager.default.createFile(atPath: url.path, contents: Data(header.utf8))
            self?.fileHandle = try? FileHandle(forWritingTo: url)
            self?.fileHandle?.seekToEndOfFile()
        }
        log("기록 시작: \(url.lastPathComponent)")
    }

    func stopRecording() {
        guard let url = recordingURL else { return }
        recordingURL = nil
        let rows = recordedRows
        writeQueue.async { [weak self] in
            try? self?.fileHandle?.close()
            self?.fileHandle = nil
            DispatchQueue.main.async { self?.recordings = self?.listRecordings() ?? [] }
        }
        log("기록 저장: \(url.lastPathComponent) (\(rows)줄)")
    }

    func deleteRecording(_ file: RecordingFile) {
        guard file.url != recordingURL else { return }
        try? FileManager.default.removeItem(at: file.url)
        recordings = listRecordings()
    }

    private func listRecordings() -> [RecordingFile] {
        let keys: [URLResourceKey] = [.contentModificationDateKey, .fileSizeKey]
        let urls = (try? FileManager.default.contentsOfDirectory(at: recordingsDir, includingPropertiesForKeys: keys)) ?? []
        return urls
            .filter { $0.pathExtension == "csv" }
            .map { url in
                let v = try? url.resourceValues(forKeys: Set(keys))
                return RecordingFile(url: url, date: v?.contentModificationDate ?? Date(), bytes: v?.fileSize ?? 0)
            }
            .sorted { $0.date > $1.date }
    }

    private func log(_ text: String) {
        events.insert(SensorEvent(time: Date(), text: text), at: 0)
        if events.count > 30 { events.removeLast(events.count - 30) }
    }
}
