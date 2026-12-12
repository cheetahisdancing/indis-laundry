import SwiftUI

/// 진동 센서 화면: ESP32 연결 · 실시간 모드 분석 · 기록 저장
struct SensorView: View {
    @Environment(LaundryStore.self) private var store

    var body: some View {
        let hub = store.sensor
        ScrollView {
            VStack(spacing: 14) {
                ConnectionCard(hub: hub)
                PhaseCard(hub: hub)
                GraphCard(hub: hub)
                LinkCard()
                RecordCard(hub: hub)
                SettingsCard(hub: hub)
                EventsCard(hub: hub)
            }
            .padding(.horizontal, 20)
            .padding(.bottom, 32)
        }
        .background(Theme.background)
        .navigationTitle("진동 센서")
        .navigationBarTitleDisplayMode(.inline)
    }
}

// MARK: - 공통

private struct SensorCard<Content: View>: View {
    let title: String
    @ViewBuilder let content: Content

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(title)
                .font(.subheadline.weight(.bold))
                .foregroundStyle(Theme.ink)
            content
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }
}

private struct Caption: View {
    let text: String
    init(_ text: String) { self.text = text }
    var body: some View {
        Text(text)
            .font(.caption)
            .foregroundStyle(Theme.subtle)
            .fixedSize(horizontal: false, vertical: true)
    }
}

// MARK: - 연결

private struct ConnectionCard: View {
    let hub: SensorHub

    var body: some View {
        let status = hub.status
        let dot: Color = status == .connected ? Color(hex: 0x15803D) : (status == .off ? Theme.subtle : Color(hex: 0xA16207))
        SensorCard(title: "ESP32 센서 연결") {
            HStack(spacing: 8) {
                Circle().fill(dot).frame(width: 10, height: 10)
                Text(status.label)
                    .font(.body.weight(.semibold))
                    .foregroundStyle(Theme.ink)
                Spacer()
                if status == .connected {
                    Text("\(hub.sampleCount)개 받음")
                        .font(.caption)
                        .foregroundStyle(Theme.subtle)
                }
            }
            if status == .off {
                PrimaryButton(title: "센서 연결", icon: "IconMagnet") { hub.connect() }
                Caption("ESP32에 indis_sensor 코드를 올리고 전원을 켠 뒤 눌러 주세요. 'INDIS'라는 이름의 센서를 찾아 연결해요.")
            } else {
                PrimaryButton(title: "연결 끊기", icon: "IconBroken", filled: false) { hub.disconnect() }
            }
        }
    }
}

// MARK: - 지금 상태

private struct PhaseCard: View {
    let hub: SensorHub

    var body: some View {
        let phase = hub.phase
        let f = hub.features
        VStack(alignment: .leading, spacing: 6) {
            Text("지금 세탁기 상태")
                .font(.caption)
                .foregroundStyle(Theme.subtle)
            if phase == .finalSpin, let eta = hub.finishETA {
                TimelineView(.periodic(from: .now, by: 1)) { context in
                    let left = max(0, eta.timeIntervalSince(context.date))
                    let minutes = Int((left / 60).rounded(.up))
                    Text(minutes > 0 ? "약 \(minutes)분 남음" : "곧 끝나요")
                        .font(.system(size: 30, weight: .bold))
                        .foregroundStyle(phase.color)
                }
                Text("마지막 탈수 중 · 끝나면 알림을 보내 드려요")
                    .font(.subheadline.weight(.bold))
                    .foregroundStyle(phase.color)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(Color.white, in: RoundedRectangle(cornerRadius: 8))
            } else {
                Text(phase.label)
                    .font(.system(size: 30, weight: .bold))
                    .foregroundStyle(phase.color)
            }
            if (phase == .idle || phase == .done) && hub.startProgressSeconds > 0 {
                Caption("진동 감지 \(Int(hub.startProgressSeconds))초째 · \(hub.settings.startSec)초 이어지면 '세탁 중'으로 바뀌어요")
            }
            Text("지금 진동: \(f.motion.label)")
                .font(.subheadline.weight(.medium))
                .foregroundStyle(Theme.ink)
            HStack(spacing: 8) {
                chip(String(format: "진동 %.3fg", f.rmsG))
                chip(f.domHz > 0 ? String(format: "주파수 %.1fHz", f.domHz) : "주파수 -")
                chip(hub.doorOpen ? "문 열림" : "문 닫힘", highlight: hub.doorOpen)
            }
            if phase.isActive && hub.stillSeconds > 0 {
                let limit = phase == .finalSpin ? hub.settings.stillToDoneSec : hub.settings.stillToDoneNoFinalSec
                Caption("진동 멈춤 \(Int(hub.stillSeconds))초 · \(limit)초 넘게 멈추면 '세탁 끝'으로 판단하고 알림을 보내요")
            }
            if !hub.isConnected {
                Caption("센서를 연결하면 실시간으로 바뀌어요.")
            }
            Button("분석 처음부터 다시") { hub.resetAnalysis() }
                .font(.footnote)
                .padding(.top, 2)
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(phase.color.opacity(0.10), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(phase.color, lineWidth: 2)
        }
    }

    private func chip(_ text: String, highlight: Bool = false) -> some View {
        Text(text)
            .font(.caption.weight(.medium))
            .foregroundStyle(highlight ? .white : Theme.ink)
            .padding(.horizontal, 10)
            .padding(.vertical, 4)
            .background(highlight ? Theme.primary : Color.white, in: Capsule())
    }
}

// MARK: - 실시간 그래프

private struct GraphCard: View {
    let hub: SensorHub

    var body: some View {
        let data = hub.graph
        let s = hub.settings
        let maxG = max(s.tumbleRmsG * 6, data.max() ?? 0, 0.2)
        SensorCard(title: "실시간 진동 (최근 10초)") {
            Canvas { ctx, size in
                func y(_ g: Double) -> CGFloat { size.height - CGFloat(min(max(g / maxG, 0), 1)) * size.height }
                let dash = StrokeStyle(lineWidth: 1, dash: [4, 4])
                var t = Path(); t.move(to: CGPoint(x: 0, y: y(s.tumbleRmsG))); t.addLine(to: CGPoint(x: size.width, y: y(s.tumbleRmsG)))
                ctx.stroke(t, with: .color(WashPhase.running.color), style: dash)
                guard data.count > 1 else { return }
                let dx = size.width / 249
                let start = 250 - data.count
                var line = Path()
                for (i, g) in data.enumerated() {
                    let p = CGPoint(x: CGFloat(start + i) * dx, y: y(g))
                    if i == 0 { line.move(to: p) } else { line.addLine(to: p) }
                }
                ctx.stroke(line, with: .color(Theme.ink), style: StrokeStyle(lineWidth: 1.5, lineJoin: .round))
            }
            .frame(height: 140)
            .background(Theme.background, in: RoundedRectangle(cornerRadius: 8))
            legend(WashPhase.running.color, String(format: "진동 기준 %.3fg (이 위면 진동 있음)", s.tumbleRmsG))
        }
    }

    private func legend(_ color: Color, _ text: String) -> some View {
        HStack(spacing: 4) {
            Rectangle().fill(color).frame(width: 14, height: 3)
            Text(text).font(.caption2).foregroundStyle(Theme.subtle)
        }
    }
}

// MARK: - 앱 기기와 연결

private struct LinkCard: View {
    @Environment(LaundryStore.self) private var store

    var body: some View {
        let linked = store.linkedMachineID.flatMap { store.machine(id: $0) }
        SensorCard(title: "앱의 세탁기와 연결") {
            Menu {
                Button("연결 안 함") { store.linkSensor(nil) }
                ForEach(store.floors, id: \.self) { floor in
                    Section("\(floor)층") {
                        ForEach(store.machines(onFloor: floor)) { m in
                            Button("\(store.currentRoom.name) \(m.name)") { store.linkSensor(m.id) }
                        }
                    }
                }
            } label: {
                HStack(spacing: 8) {
                    SVGIcon(name: "IconWasher", size: 20, color: linked != nil ? Theme.primary : Theme.subtle)
                    Text(linked.map { "\(store.roomName(of: $0.id)) \($0.name)" } ?? "연결 안 함")
                        .font(.body.weight(.medium))
                        .foregroundStyle(Theme.ink)
                    Spacer()
                    Text("변경").font(.footnote).foregroundStyle(Theme.subtle)
                }
                .padding(12)
                .overlay { RoundedRectangle(cornerRadius: 10).strokeBorder(Theme.border, lineWidth: 1) }
            }
            Caption("연결하면 이 기기 카드가 센서대로 바뀌어요: 진동 30초 이상 → 사용 중, 마지막 탈수 → 5분 남음, 진동 멈춤 → 수거 대기 + 알림, 문 열림 → 사용 가능.")
        }
    }
}

// MARK: - 기록

private struct RecordCard: View {
    let hub: SensorHub

    var body: some View {
        SensorCard(title: "기록 저장 (CSV)") {
            Toggle(isOn: Binding(get: { hub.autoRecord }, set: { hub.setAutoRecord($0) })) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("연결되면 자동으로 계속 기록")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(Theme.ink)
                    Caption("센서가 연결되어 있는 동안 모든 진동을 저장해요. 1시간마다 새 파일로 나눠요.")
                }
            }
            .tint(Theme.primary)

            if hub.recordingURL == nil {
                PrimaryButton(title: "기록 시작", icon: "IconTimer", filled: hub.isConnected) {
                    if hub.isConnected { hub.startRecording() }
                }
                Caption("100Hz 원본 값(X·Y·Z mV)과 문 상태, 분석 결과, 아래에서 고른 정답 라벨이 한 줄씩 저장돼요.")
            } else {
                TimelineView(.periodic(from: .now, by: 1)) { context in
                    let sec = Int(context.date.timeIntervalSince(hub.recordingStartedAt))
                    Text("기록 중 · \(sec / 60)분 \(sec % 60)초 · \(hub.recordedRows)줄")
                        .font(.body.weight(.bold))
                        .foregroundStyle(Color(hex: 0xB91C1C))
                }
                PrimaryButton(title: "기록 중지하고 저장", icon: "IconAvailable") { hub.stopRecording() }
            }

            Text("지금 실제 상태 (정답 라벨)")
                .font(.caption.weight(.bold))
                .foregroundStyle(Theme.ink)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    labelChip(nil)
                    ForEach(TruthLabel.allCases, id: \.self) { labelChip($0) }
                }
            }
            Caption("세탁기 앞에서 실제 단계가 바뀔 때마다 눌러 두면, 나중에 분석 기준을 맞추거나 학습 데이터로 쓸 수 있어요.")

            if !hub.recordings.isEmpty {
                Text("저장된 기록")
                    .font(.caption.weight(.bold))
                    .foregroundStyle(Theme.ink)
                ForEach(hub.recordings.prefix(10)) { file in
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(file.name).font(.footnote).foregroundStyle(Theme.ink).lineLimit(1)
                            Text("\(file.date.formatted(date: .numeric, time: .shortened)) · \(String(format: "%.1f MB", Double(file.bytes) / 1_048_576))")
                                .font(.caption2)
                                .foregroundStyle(Theme.subtle)
                        }
                        Spacer()
                        ShareLink(item: file.url) { Text("공유").font(.footnote) }
                        Button("삭제") { hub.deleteRecording(file) }
                            .font(.footnote)
                            .tint(Color(hex: 0xB91C1C))
                            .disabled(file.url == hub.recordingURL)
                    }
                }
            }
        }
    }

    private func labelChip(_ opt: TruthLabel?) -> some View {
        let on = hub.label == opt
        return Button {
            hub.label = opt
        } label: {
            Text(opt?.label ?? "없음")
                .font(.footnote.weight(.semibold))
                .foregroundStyle(on ? .white : Theme.ink)
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .background(on ? (opt?.color ?? Theme.ink) : Theme.mutedFill, in: Capsule())
        }
        .buttonStyle(.plain)
    }
}

// MARK: - 판단 기준

private struct SettingsCard: View {
    let hub: SensorHub

    var body: some View {
        let s = hub.settings
        SensorCard(title: "판단 기준 (민감도)") {
            slider(String(format: "진동으로 볼 세기: %.3fg", s.tumbleRmsG),
                   value: s.tumbleRmsG, range: 0.01...0.30) { var n = s; n.tumbleRmsG = $0; hub.updateSettings(n) }
            slider("진동이 이만큼 이어지면 '세탁 중': \(s.startSec)초",
                   value: Double(s.startSec), range: 5...120) { var n = s; n.startSec = Int($0); hub.updateSettings(n) }
            slider("마지막 탈수 후 이만큼 멈추면 '세탁 끝': \(s.stillToDoneSec)초",
                   value: Double(s.stillToDoneSec), range: 5...300) { var n = s; n.stillToDoneSec = Int($0); hub.updateSettings(n) }
            slider("마지막 탈수를 못 찾았을 때 '세탁 끝'까지: \(s.stillToDoneNoFinalSec)초",
                   value: Double(s.stillToDoneNoFinalSec), range: 10...900) { var n = s; n.stillToDoneNoFinalSec = Int($0); hub.updateSettings(n) }
            PrimaryButton(title: "지금 상태로 보정 (멈춰 있을 때)", icon: "IconWeight", filled: false) {
                hub.calibrateStill()
            }
            Caption("마지막 탈수는 강한 진동(10~18Hz)이 \(s.finalSpinSec)초 넘게 이어질 때 감지하고 \(s.finalSpinMinutesLeft)분 남았다고 알려요. 손으로 시연할 때: 시작 시간을 10초, 끝 시간을 10초로 줄이고 → 10초 넘게 흔들기 = 세탁 중, 가만히 두기 = 세탁 끝 + 알림, 문 센서 자석 떼기 = 빨래 수거.")
        }
    }

    private func slider(_ label: String, value: Double, range: ClosedRange<Double>, onChange: @escaping (Double) -> Void) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(label).font(.footnote).foregroundStyle(Theme.ink)
            Slider(value: Binding(get: { value }, set: onChange), in: range)
                .tint(Theme.primary)
        }
    }
}

// MARK: - 이벤트

private struct EventsCard: View {
    let hub: SensorHub

    var body: some View {
        if !hub.events.isEmpty {
            SensorCard(title: "감지 기록") {
                ForEach(hub.events.prefix(12)) { e in
                    HStack(alignment: .top, spacing: 8) {
                        Text(e.time.formatted(date: .omitted, time: .standard))
                            .font(.caption)
                            .foregroundStyle(Theme.subtle)
                            .frame(width: 70, alignment: .leading)
                        Text(e.text)
                            .font(.footnote)
                            .foregroundStyle(Theme.ink)
                    }
                }
            }
        }
    }
}
