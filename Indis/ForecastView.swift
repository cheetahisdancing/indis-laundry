import SwiftUI

/// 혼잡도(0~1) → 색 (한산: 연한 파랑 → 보통: 살구 → 붐빔: 주황)
func busyColor(_ v: Double) -> Color {
    func mix(_ a: (Double, Double, Double), _ b: (Double, Double, Double), _ t: Double) -> Color {
        Color(red: (a.0 + (b.0 - a.0) * t) / 255, green: (a.1 + (b.1 - a.1) * t) / 255, blue: (a.2 + (b.2 - a.2) * t) / 255)
    }
    let quiet = (230.0, 238.0, 255.0), middle = (247.0, 201.0, 139.0), busy = (194.0, 65.0, 12.0)
    return v < 0.5 ? mix(quiet, middle, v / 0.5) : mix(middle, busy, (v - 0.5) / 0.5)
}

/// 다음 주 혼잡 예측: 요일 × 시간대 히트맵
struct ForecastView: View {
    @Environment(LaundryStore.self) private var store
    @State private var selectedDay = 0
    @State private var selectedSlot = 0
    @State private var didSelect = false

    var body: some View {
        let forecast = store.forecast()
        let busiest = forecast.busiest
        let quietest = forecast.quietest
        let day = didSelect ? selectedDay : busiest.0
        let slot = didSelect ? selectedSlot : busiest.1

        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                RoomPickerMenu()

                HStack(spacing: 10) {
                    insightTile(title: "가장 붐빌 때",
                                value: "\(forecast.dayLabel(busiest.0)) \(forecast.slotLabel(busiest.1))",
                                detail: "예상 대기 약 \(forecast.waitMinutes(busiest.0, busiest.1))분",
                                color: Color(hex: 0xC2410C))
                    insightTile(title: "추천 시간",
                                value: "\(forecast.dayLabel(quietest.0)) \(forecast.slotLabel(quietest.1))",
                                detail: "바로 쓸 가능성이 높아요",
                                color: Theme.primary)
                }

                VStack(alignment: .leading, spacing: 4) {
                    Text("\(store.currentRoom.name) · \(forecast.rangeLabel)")
                        .font(.footnote.weight(.bold))
                        .foregroundStyle(Theme.ink)
                        .padding(.bottom, 6)
                    heatmap(forecast, day: day, slot: slot)
                }
                .padding(12)
                .background(Theme.card, in: RoundedRectangle(cornerRadius: 14, style: .continuous))

                selectedInfo(forecast, day: day, slot: slot)
                legend

                Text("실제 서비스에서는 지난 몇 주의 세탁기 사용 기록으로 예측해요. 지금은 인터뷰에서 들은 패턴(밤 9시 이후·일요일 밤 붐빔, 오전 한산, 주말 낮 증가)으로 만든 예시 데이터예요.")
                    .font(.caption)
                    .foregroundStyle(Theme.subtle)
            }
            .padding(.horizontal, 20)
            .padding(.bottom, 24)
        }
        .background(Theme.background)
        .navigationTitle("다음 주 혼잡 예측")
        .navigationBarTitleDisplayMode(.inline)
        .onChange(of: store.selectedRoomID) { didSelect = false }
    }

    private func heatmap(_ f: WeekForecast, day: Int, slot: Int) -> some View {
        let labelWidth: CGFloat = 40
        return VStack(spacing: 0) {
            HStack(spacing: 0) {
                Color.clear.frame(width: labelWidth, height: 1)
                ForEach(f.dates.indices, id: \.self) { d in
                    VStack(spacing: 0) {
                        Text(f.dayLabel(d))
                            .font(.footnote.weight(.bold))
                            .foregroundStyle(d >= 5 ? Color(hex: 0xB91C1C) : Theme.ink)
                        Text(f.dateLabel(d)).font(.system(size: 10)).foregroundStyle(Theme.subtle)
                    }
                    .frame(maxWidth: .infinity)
                }
            }
            ForEach(f.slotStarts.indices, id: \.self) { s in
                HStack(spacing: 0) {
                    Text("\(f.slotStarts[s])시")
                        .font(.caption2)
                        .foregroundStyle(Theme.subtle)
                        .frame(width: labelWidth, alignment: .leading)
                    ForEach(f.dates.indices, id: \.self) { d in
                        let v = f.busy[d][s]
                        let isSel = d == day && s == slot
                        RoundedRectangle(cornerRadius: 6)
                            .fill(busyColor(v))
                            .overlay {
                                if isSel { RoundedRectangle(cornerRadius: 6).strokeBorder(Theme.ink, lineWidth: 2) }
                            }
                            .frame(height: 26)
                            .padding(2)
                            .frame(maxWidth: .infinity)
                            .contentShape(Rectangle())
                            .onTapGesture {
                                selectedDay = d
                                selectedSlot = s
                                didSelect = true
                            }
                            .accessibilityElement()
                            .accessibilityLabel("\(f.dayLabel(d)) \(f.slotLabel(s)), \(f.levelLabel(v))")
                            .accessibilityAddTraits(.isButton)
                    }
                }
            }
        }
    }

    private func selectedInfo(_ f: WeekForecast, day: Int, slot: Int) -> some View {
        let v = f.busy[day][slot]
        let wait = f.waitMinutes(day, slot)
        return HStack(spacing: 10) {
            RoundedRectangle(cornerRadius: 5).fill(busyColor(v)).frame(width: 18, height: 18)
            VStack(alignment: .leading, spacing: 2) {
                Text("\(f.dayLabel(day))요일 (\(f.dateLabel(day))) \(f.slotLabel(slot))")
                    .font(.subheadline.weight(.bold))
                    .foregroundStyle(Theme.ink)
                Text("\(f.levelLabel(v)) · " + (wait == 0 ? "대기 없이 쓸 수 있을 것 같아요" : "예상 대기 약 \(wait)분"))
                    .font(.footnote)
                    .foregroundStyle(Theme.subtle)
            }
            Spacer()
            Text("\(Int(v * 100))%")
                .font(.headline)
                .foregroundStyle(Theme.ink)
        }
        .padding(14)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    private func insightTile(title: String, value: String, detail: String, color: Color) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title).font(.caption).foregroundStyle(Theme.subtle)
            Text(value).font(.headline).foregroundStyle(color)
            Text(detail).font(.caption).foregroundStyle(Theme.subtle)
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    private var legend: some View {
        HStack(spacing: 4) {
            Spacer()
            Text("한산").font(.caption).foregroundStyle(Theme.subtle)
            ForEach([0.0, 0.25, 0.5, 0.75, 1.0], id: \.self) { v in
                RoundedRectangle(cornerRadius: 3).fill(busyColor(v)).frame(width: 26, height: 12)
            }
            Text("붐빔").font(.caption).foregroundStyle(Theme.subtle)
            Spacer()
        }
    }
}
