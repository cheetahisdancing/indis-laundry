import SwiftUI

/// 세탁실 지도: 층별 평면도 위에 기기 위치와 상태를 보여줌
struct MapView: View {
    @Environment(LaundryStore.self) private var store
    let onOpenMachine: (UUID) -> Void
    @State private var floor: Int = 1

    var body: some View {
        let recommended = store.recommendedWasher()
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                RoomPickerMenu()

                if let recommended {
                    recommendBanner(recommended)
                }

                floorTabs

                FloorPlan(floor: floor, recommendedID: recommended?.id, onOpenMachine: onOpenMachine)

                legend
                Text("지도에서 기기를 누르면 상세 화면이 열려요. 층마다 세탁실 배치는 같아요.")
                    .font(.caption)
                    .foregroundStyle(Theme.subtle)
            }
            .padding(.horizontal, 20)
            .padding(.bottom, 24)
        }
        .background(Theme.background)
        .navigationTitle("세탁실 지도")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { floor = recommended?.floor ?? store.floors.first ?? 1 }
        .onChange(of: store.selectedRoomID) {
            if !store.floors.contains(floor) { floor = store.floors.first ?? 1 }
        }
    }

    private func recommendBanner(_ machine: Machine) -> some View {
        let state = machine.displayState(at: store.now)
        let detail = state == .available
            ? "지금 바로 쓸 수 있어요"
            : "\(Machine.minutesText(machine.remainingSeconds(at: store.now) ?? 0)) 뒤에 비어요"
        return Button {
            floor = machine.floor
        } label: {
            HStack(spacing: 10) {
                SVGIcon(name: "IconMap", size: 22, color: Theme.primary)
                VStack(alignment: .leading, spacing: 2) {
                    Text("가장 빨리 쓸 수 있는 세탁기")
                        .font(.caption)
                        .foregroundStyle(Color(hex: 0x1E3A8A))
                    Text("\(machine.name) · \(detail)")
                        .font(.subheadline.weight(.bold))
                        .foregroundStyle(Theme.primary)
                }
                Spacer()
                Text("위치 보기")
                    .font(.caption)
                    .foregroundStyle(Theme.primary)
            }
            .padding(12)
            .background(Theme.primarySoft, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        }
        .buttonStyle(.plain)
    }

    private var floorTabs: some View {
        HStack(spacing: 8) {
            ForEach(store.floors, id: \.self) { f in
                let on = f == floor
                Button {
                    floor = f
                } label: {
                    Text("\(f)층")
                        .font(.subheadline.weight(.bold))
                        .foregroundStyle(on ? .white : Theme.ink)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(on ? Theme.ink : Theme.card, in: RoundedRectangle(cornerRadius: 10))
                        .overlay {
                            RoundedRectangle(cornerRadius: 10).strokeBorder(on ? Theme.ink : Theme.border, lineWidth: 1)
                        }
                }
                .buttonStyle(.plain)
            }
        }
    }

    private var legend: some View {
        HStack {
            ForEach([DisplayState.available, .running, .soon, .pickup, .broken], id: \.label) { s in
                HStack(spacing: 4) {
                    Circle().fill(s.color).frame(width: 10, height: 10)
                    Text(s.label).font(.caption2).foregroundStyle(Theme.subtle)
                }
                if s != .broken { Spacer(minLength: 4) }
            }
        }
    }
}

/// 한 층의 평면도 (위쪽 벽: 세탁기1·세탁기2·건조기 / 가운데: 정리대·선반 / 아래: 입구)
private struct FloorPlan: View {
    @Environment(LaundryStore.self) private var store
    let floor: Int
    let recommendedID: UUID?
    let onOpenMachine: (UUID) -> Void

    var body: some View {
        let machines = store.machines(onFloor: floor)   // 세탁기 먼저, 그다음 건조기
        GeometryReader { geo in
            let w = geo.size.width
            let h = geo.size.height
            ZStack(alignment: .topLeading) {
                Color.white
                // 벽 (아래쪽 가운데는 입구라 비워 둠)
                Path { p in
                    p.move(to: CGPoint(x: w * 0.38, y: h))
                    p.addLine(to: CGPoint(x: 0, y: h))
                    p.addLine(to: CGPoint(x: 0, y: 0))
                    p.addLine(to: CGPoint(x: w, y: 0))
                    p.addLine(to: CGPoint(x: w, y: h))
                    p.addLine(to: CGPoint(x: w * 0.62, y: h))
                }
                .stroke(Theme.ink, lineWidth: 4)
                // 문이 열리는 호
                Path { p in
                    let r = w * 0.24
                    p.addArc(center: CGPoint(x: w * 0.38, y: h), radius: r,
                             startAngle: .degrees(0), endAngle: .degrees(-90), clockwise: true)
                }
                .stroke(Theme.border, style: StrokeStyle(lineWidth: 1.5, dash: [6, 6]))

                ForEach(Array(machines.enumerated()), id: \.element.id) { i, m in
                    MapMachineTile(
                        machine: m,
                        now: store.now,
                        recommended: m.id == recommendedID,
                        watchers: store.watcherCount(m)
                    ) { onOpenMachine(m.id) }
                    .frame(width: w * 0.28, height: h * 0.33)
                    .offset(x: w * (0.05 + Double(i) * 0.31), y: h * 0.05)
                }

                fixture("빨래 정리대", x: 0.05, y: 0.50, fw: 0.42, fh: 0.16, w: w, h: h)
                fixture("세제·바구니 선반", x: 0.66, y: 0.48, fw: 0.29, fh: 0.30, w: w, h: h)

                // 입구
                VStack(spacing: 2) {
                    Circle().fill(Theme.primary).frame(width: 10, height: 10)
                    Text("입구 (현재 위치)")
                        .font(.caption2.weight(.bold))
                        .foregroundStyle(Theme.primary)
                }
                .frame(width: w * 0.3)
                .offset(x: w * 0.35, y: h * 0.86)
            }
        }
        .aspectRatio(0.95, contentMode: .fit)
        .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
    }

    private func fixture(_ label: String, x: Double, y: Double, fw: Double, fh: Double, w: CGFloat, h: CGFloat) -> some View {
        Text(label)
            .font(.caption2)
            .foregroundStyle(Theme.subtle)
            .multilineTextAlignment(.center)
            .padding(4)
            .frame(width: w * fw, height: h * fh)
            .background(Theme.mutedFill, in: RoundedRectangle(cornerRadius: 8))
            .offset(x: w * x, y: h * y)
    }
}

private struct MapMachineTile: View {
    let machine: Machine
    let now: Date
    let recommended: Bool
    let watchers: Int
    let action: () -> Void

    var body: some View {
        let state = machine.displayState(at: now)
        let short: String = state.isSpinning
            ? "\(Machine.minutesText(machine.remainingSeconds(at: now) ?? 0)) 남음"
            : state.label
        Button(action: action) {
            VStack(spacing: 4) {
                MachineIcon(kind: machine.kind, state: state, size: 34)
                    .padding(.bottom, 4)
                Text("\(machine.kind.label)\(machine.number)")
                    .font(.footnote.weight(.bold))
                    .foregroundStyle(Theme.ink)
                    .lineLimit(1)
                Text(short)
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(state.color)
                    .lineLimit(1)
                if watchers > 0 {
                    HStack(spacing: 2) {
                        SVGIcon(name: "IconEye", size: 11, color: Theme.subtle)
                        Text("\(watchers)").font(.caption2).foregroundStyle(Theme.subtle)
                    }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(state.color.opacity(0.08), in: RoundedRectangle(cornerRadius: 12))
            .overlay {
                RoundedRectangle(cornerRadius: 12).strokeBorder(state.color, lineWidth: recommended ? 3 : 1.5)
            }
            .overlay(alignment: .topTrailing) {
                if recommended {
                    Text("추천")
                        .font(.caption2.weight(.bold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(Theme.primary, in: Capsule())
                        .offset(x: 4, y: -6)
                }
            }
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(machine.name), \(machine.statusText(at: now))\(recommended ? ", 추천" : "")")
    }
}
