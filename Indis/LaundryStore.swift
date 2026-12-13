import Foundation
import Observation

/// 앱 전체 상태. 지금은 예시 데이터로 동작하고,
/// 나중에 실제 서버/센서와 연결할 때 이 클래스만 바꾸면 됩니다.
@Observable
final class LaundryStore {
    // MARK: - 상태

    var now = Date()
    let rooms: [LaundryRoom]
    var selectedRoomID: String
    private(set) var machinesByRoom: [String: [Machine]]

    /// 즐겨찾는 기기 (건물·층·종류·번호로 만든 고정 키, 앱을 껐다 켜도 유지)
    private(set) var favoriteKeys: Set<String> = []

    /// '빈 세탁기 생기면 알림' 켜짐 여부
    var notifyWhenFree = false
    /// 끝나면 알림 받기로 한 기기들
    private(set) var notifyMachineIDs: Set<UUID> = []

    /// 다른 사람 빨래가 수거 대기로 이만큼 지나면 꺼내 간 것으로 시뮬레이션
    private let simulatedPickupDelay: TimeInterval = 8 * 60

    @ObservationIgnored private var timer: Timer? = nil

    // 센서 시연 (문 자석 센서 + 무게 센서)
    /// 지금 문이 열려 있는 기기
    private(set) var doorOpenIDs: Set<UUID> = []
    /// 무게 센서가 0kg으로 떨어진 기기 (문 열림 시뮬레이션 중)
    private(set) var emptiedIDs: Set<UUID> = []

    /// QR 스캔이나 링크로 열어 달라는 기기
    var requestedMachineID: UUID?
    /// 화면 아래에 잠깐 띄우는 안내 메시지
    private(set) var message: ToastMessage?

    /// 실제 ESP32 진동 센서
    let sensor = SensorHub()
    /// 센서 → 그 센서로 상태를 바꿀 앱 안의 기기 (센서 여러 대를 각각 다른 기기에 연결)
    private(set) var sensorLinks: [UUID: UUID] = [:]

    // 웹 현황 중계
    /// 이 휴대폰이 웹 현황을 올리는지 (세탁실 센서와 연결된 휴대폰 한 대만 켜 두세요)
    private(set) var webShareOn = UserDefaults.standard.bool(forKey: LaundryStore.webShareDefaultsKey)
    /// Firebase Realtime Database 주소
    private(set) var webDBURL = UserDefaults.standard.string(forKey: LaundryStore.webDBDefaultsKey) ?? WebStatus.defaultDBURL
    /// 마지막으로 웹에 올린 시각 (성공한 것만)
    private(set) var webLastSentAt: Date?
    /// 마지막 전송이 실패했으면 그 이유
    private(set) var webLastError: String?
    @ObservationIgnored private var webSending = false
    @ObservationIgnored private var webLastAttemptAt = Date.distantPast
    @ObservationIgnored private var webLastSentSignature: String?

    // MARK: - 초기화

    init() {
        var rooms: [LaundryRoom] = []
        for n in 1...10 {
            rooms.append(LaundryRoom(id: "dorm\(n)", name: "생활관 \(n)동", group: "생활관"))
        }
        for n in 1...3 {
            rooms.append(LaundryRoom(id: "female\(n)", name: "여사 \(n)동", group: "여사"))
        }
        self.rooms = rooms
        self.selectedRoomID = rooms[0].id

        var rng = SeededGenerator(seed: 2026)
        let start = Date()
        var machines: [String: [Machine]] = [:]
        for (index, room) in rooms.enumerated() {
            machines[room.id] = LaundryStore.sampleMachines(roomIndex: index, now: start, rng: &rng)
        }
        self.machinesByRoom = machines
        self.favoriteKeys = Set(UserDefaults.standard.stringArray(forKey: LaundryStore.favoritesDefaultsKey) ?? [])

        let t = Timer(timeInterval: 1, repeats: true) { [weak self] _ in
            self?.tick()
        }
        RunLoop.main.add(t, forMode: .common)
        timer = t

        sensor.onPhaseChanged = { [weak self] unit, phase, previous in
            self?.applySensorPhase(unit, phase, previous: previous)
        }
        sensor.onCollected = { [weak self] unit in
            guard let self, let id = self.sensorLinks[unit.id],
                  let state = self.machine(id: id)?.displayState(at: self.now) else { return }
            // 수거 대기뿐 아니라, '세탁 끝' 판단 전에 문을 열고 꺼낸 경우(아직 사용 중 표시)도 비움
            guard state == .pickup || state == .running || state == .soon else { return }
            self.cancelNotify(id)
            self.markCollected(id)
            self.showMessage("\(self.roomName(of: id)) \(self.machine(id: id)?.name ?? "") 문 열림 감지 → 빨래를 꺼낸 것으로 처리했어요")
        }
        sensor.onMessage = { [weak self] text in self?.showMessage(text) }
        sensor.onFinalSpin = { [weak self] unit, minutes in self?.applyFinalSpin(unit, minutesLeft: minutes) }
    }

    deinit {
        timer?.invalidate()
    }

    // MARK: - 읽기용 값

    var currentRoom: LaundryRoom {
        rooms.first { $0.id == selectedRoomID } ?? rooms[0]
    }

    var roomGroups: [String] { ["생활관", "여사"] }

    func rooms(in group: String) -> [LaundryRoom] {
        rooms.filter { $0.group == group }
    }

    var machines: [Machine] {
        machinesByRoom[selectedRoomID] ?? []
    }

    var floors: [Int] {
        Array(Set(machines.map { $0.floor })).sorted()
    }

    func machines(onFloor floor: Int) -> [Machine] {
        machines
            .filter { $0.floor == floor }
            .sorted { ($0.kind == .washer ? 0 : 1, $0.number) < ($1.kind == .washer ? 0 : 1, $1.number) }
    }

    // MARK: - 즐겨찾기

    private static let favoritesDefaultsKey = "favoriteMachines"
    private static let webShareDefaultsKey = "webShareOn"
    private static let webDBDefaultsKey = "webDBURL"

    /// 건물·층·종류·번호로 만든 고정 키 (UUID는 실행할 때마다 바뀌므로)
    private func favoriteKey(for machine: Machine) -> String? {
        guard let roomID = roomID(of: machine.id) else { return nil }
        return "\(roomID)|\(machine.floor)|\(machine.kind.rawValue)|\(machine.number)"
    }

    func isFavorite(_ machine: Machine) -> Bool {
        guard let key = favoriteKey(for: machine) else { return false }
        return favoriteKeys.contains(key)
    }

    func toggleFavorite(_ machine: Machine) {
        guard let key = favoriteKey(for: machine) else { return }
        if favoriteKeys.contains(key) {
            favoriteKeys.remove(key)
        } else {
            favoriteKeys.insert(key)
        }
        UserDefaults.standard.set(Array(favoriteKeys).sorted(), forKey: LaundryStore.favoritesDefaultsKey)
    }

    /// 즐겨찾는 기기 전체 (건물 순서 → 층 → 세탁기/건조기 → 번호)
    var favoriteMachines: [FavoriteItem] {
        var result: [FavoriteItem] = []
        for room in rooms {
            let list = (machinesByRoom[room.id] ?? [])
                .filter { favoriteKeys.contains("\(room.id)|\($0.floor)|\($0.kind.rawValue)|\($0.number)") }
                .sorted { ($0.floor, $0.kind == .washer ? 0 : 1, $0.number) < ($1.floor, $1.kind == .washer ? 0 : 1, $1.number) }
            for m in list { result.append(FavoriteItem(room: room, machine: m)) }
        }
        return result
    }

    func machine(id: UUID) -> Machine? {
        for list in machinesByRoom.values {
            if let m = list.first(where: { $0.id == id }) { return m }
        }
        return nil
    }

    func roomName(of machineID: UUID) -> String {
        guard let roomID = roomID(of: machineID) else { return "세탁실" }
        return rooms.first { $0.id == roomID }?.name ?? "세탁실"
    }

    func availableCount(_ kind: MachineKind) -> Int {
        machines.filter { $0.kind == kind && $0.displayState(at: now) == .available }.count
    }

    /// 가장 빨리 비는 기기까지 남은 시간 문구
    func soonestWaitText(_ kind: MachineKind) -> String {
        if availableCount(kind) > 0 { return "지금 바로" }
        let lefts = machines
            .filter { $0.kind == kind }
            .compactMap { $0.remainingSeconds(at: now) }
        guard let soonest = lefts.min() else { return "정보 없음" }
        return Machine.minutesText(soonest)
    }

    func isNotifying(_ machine: Machine) -> Bool {
        notifyMachineIDs.contains(machine.id)
    }

    // MARK: - 동작

    func refresh() {
        now = Date()
    }

    func start(_ id: UUID, course: WashCourse) {
        let startedAt = Date()
        update(id) {
            $0.status = .running(startedAt: startedAt,
                                 endsAt: startedAt.addingTimeInterval(course.seconds),
                                 course: course)
            $0.startedByMe = true
            $0.lastRemindedAt = nil
        }
    }

    func markCollected(_ id: UUID) {
        update(id) {
            $0.status = .available
            $0.startedByMe = false
            $0.lastRemindedAt = nil
        }
        if let m = machine(id: id) { machineBecameFree(m) }
    }

    func reportBroken(_ id: UUID) {
        cancelNotify(id)
        update(id) {
            $0.status = .broken
            $0.startedByMe = false
        }
    }

    func markFixed(_ id: UUID) {
        update(id) { $0.status = .available }
        if let m = machine(id: id) { machineBecameFree(m) }
    }

    func toggleNotify(_ machine: Machine) {
        if notifyMachineIDs.contains(machine.id) {
            cancelNotify(machine.id)
            return
        }
        guard case .running(_, let endsAt, let course) = machine.status else { return }
        notifyMachineIDs.insert(machine.id)
        NotificationManager.shared.schedule(
            id: machine.id.uuidString,
            title: "\(machine.name) 세탁이 끝났어요",
            body: "\(roomName(of: machine.id)) \(machine.name) · \(course.name) 코스가 끝났어요. 빨래를 꺼내 주세요.",
            at: endsAt
        )
    }

    /// 수거 대기 3분이 지난 기기의 주인에게 알림 보내기.
    /// 프로토타입에서는 '주인이 받게 될 알림'을 이 기기에 띄워서 보여줍니다.
    @discardableResult
    func remindOwner(_ id: UUID) -> Bool {
        guard let m = machine(id: id),
              m.isPickupOverdue(at: now),
              m.secondsUntilRemindable(at: now) <= 0,
              let since = m.pickupSince(at: now) else { return false }

        let minutes = Int(now.timeIntervalSince(since) / 60)
        update(id) { $0.lastRemindedAt = Date() }
        NotificationManager.shared.sendNow(
            title: "빨래를 꺼내 주세요",
            body: "\(roomName(of: id)) \(m.name) 세탁이 끝난 지 \(minutes)분이 지났어요. 다음 사람이 기다리고 있어요."
        )
        return true
    }

    func setNotifyWhenFree(_ on: Bool) {
        notifyWhenFree = on
        if on { NotificationManager.shared.requestPermission() }
    }

    // MARK: - 같이 지켜보는 사람 수

    /// 이 기기를 지켜보고 있는 사람 수 (프로토타입은 시뮬레이션).
    /// 곧 끝나는 기기일수록 많이 보고, 45초마다 조금씩 바뀜. includeMe면 내 알림도 포함.
    func watcherCount(_ machine: Machine, includeMe: Bool = true) -> Int {
        let range: ClosedRange<Int>
        switch machine.displayState(at: now) {
        case .soon: range = 1...4
        case .running: range = 0...2
        case .pickup: range = 1...3
        default: range = 0...0
        }
        var others = 0
        if range.upperBound > 0 {
            // 예전에는 45초마다 범위 안에서 아무 숫자나 골라 0→3→1처럼 튀었음.
            // 기기마다 다른 지점에서 시작하는 느린 물결로 바꿔 한 번에 1명 정도씩만 바뀌게 함.
            let key = favoriteKey(for: machine) ?? machine.id.uuidString
            let start = Double(LaundryStore.stableHash(key) % 1000) / 1000 * 2 * Double.pi
            let slot = (now.timeIntervalSince1970 / 45).rounded(.down)
            let wave = (sin(start + slot * 0.6) + 1) / 2
            let span = Double(range.upperBound - range.lowerBound)
            others = range.lowerBound + Int((wave * span).rounded())
        }
        return others + (includeMe && isNotifying(machine) ? 1 : 0)
    }

    /// 실행할 때마다 바뀌지 않는 문자열 해시
    static func stableHash(_ s: String) -> Int {
        var h: UInt32 = 0
        for b in s.utf8 { h = h &* 31 &+ UInt32(b) }
        return Int(h)
    }

    // MARK: - 센서 시연 (문 자석 센서 + 무게 센서)

    /// 무게 센서 값(kg). 돌아가는 중이거나 수거 대기면 빨래 무게, 아니면 0
    func loadKg(_ machine: Machine) -> Double {
        if emptiedIDs.contains(machine.id) { return 0 }
        switch machine.status {
        case .running, .pickup:
            let key = favoriteKey(for: machine) ?? machine.id.uuidString
            return 2.5 + Double(LaundryStore.stableHash(key) % 41) / 10
        default:
            return 0
        }
    }

    func isDoorOpen(_ machine: Machine) -> Bool { doorOpenIDs.contains(machine.id) }

    /// 문 자석 센서 시연: 문이 열림 → 무게가 0kg으로 떨어짐 → '빨래 꺼냄'으로 자동 처리 → 문 닫힘
    func simulateDoorOpen(_ id: UUID) {
        guard !doorOpenIDs.contains(id) else { return }
        doorOpenIDs.insert(id)
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { [weak self] in
            self?.emptiedIDs.insert(id)
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.1) { [weak self] in
            guard let self else { return }
            if self.machine(id: id)?.displayState(at: self.now) == .pickup {
                self.markCollected(id)
                self.showMessage("문 열림 + 무게 0kg 감지 → 빨래를 꺼낸 것으로 자동 처리했어요")
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 3.6) { [weak self] in
            self?.doorOpenIDs.remove(id)
            self?.emptiedIDs.remove(id)
        }
    }

    // MARK: - QR 코드

    /// 세탁기에 붙일 QR 내용: 웹 현황 주소 (https://.../?r={건물}&m={층}-{종류}-{번호}).
    /// 카메라로 찍으면 앱이 없어도 웹에서 이 기기 현황이 보이고, 앱의 'QR 스캔'으로 찍으면 앱에서 열려요.
    func qrContent(_ machine: Machine) -> String? {
        guard let roomID = roomID(of: machine.id) else { return nil }
        return WebStatus.webURL(roomID: roomID, machine: machine)
    }

    /// 앱 바로 열기 링크: indis://machine/{건물}/{층}/{종류}/{번호} (예전 QR도 계속 동작)
    func appLink(_ machine: Machine) -> String? {
        guard let roomID = roomID(of: machine.id) else { return nil }
        return "indis://machine/\(roomID)/\(machine.floor)/\(machine.kind.rawValue)/\(machine.number)"
    }

    /// QR/링크 내용으로 기기 찾기 → 그 건물로 바꾸고 상세 화면 열기 (웹 주소 QR, 예전 indis:// QR 모두)
    func openFromQR(_ raw: String?) {
        guard let raw, let url = URL(string: raw) else {
            showMessage("인디스 세탁기 QR 코드가 아니에요")
            return
        }
        var target: WebStatus.Target?
        if url.scheme == "indis", url.host == "machine" {
            let seg = url.pathComponents.filter { $0 != "/" }
            if seg.count == 4, let floor = Int(seg[1]), let number = Int(seg[3]),
               let kind = MachineKind(rawValue: seg[2]) {
                target = WebStatus.Target(roomID: seg[0], floor: floor, kind: kind, number: number)
            }
        } else {
            target = WebStatus.parseWebURL(url)
        }
        guard let target,
              let found = machinesByRoom[target.roomID]?.first(where: {
                  $0.floor == target.floor && $0.kind == target.kind && $0.number == target.number
              })
        else {
            showMessage("인디스 세탁기 QR 코드가 아니에요")
            return
        }
        selectedRoomID = target.roomID
        requestedMachineID = found.id
    }

    // MARK: - 웹 현황 중계 (앱 없는 사람이 QR로 보는 웹 페이지에 현황 올리기)

    /// 중계 켜기/끄기. 켤 때 주소가 잘못됐으면 false
    @discardableResult
    func setWebShare(_ on: Bool, dbURL: String) -> Bool {
        if on {
            guard let url = WebStatus.normalizeDBURL(dbURL) else {
                webLastError = "https:// 로 시작하는 Firebase 주소를 넣어 주세요"
                return false
            }
            webDBURL = url
        }
        webShareOn = on
        webLastError = nil
        webLastSentSignature = nil
        webLastAttemptAt = .distantPast
        UserDefaults.standard.set(on, forKey: LaundryStore.webShareDefaultsKey)
        UserDefaults.standard.set(webDBURL, forKey: LaundryStore.webDBDefaultsKey)
        return true
    }

    /// 1초마다: 바뀐 게 있으면(최소 5초 간격) 또는 1분마다 한 번 웹에 올림
    private func publishWebIfNeeded() {
        guard webShareOn, !webSending, let url = WebStatus.normalizeDBURL(webDBURL) else { return }
        let t = Date()
        guard t.timeIntervalSince(webLastAttemptAt) >= WebStatus.minInterval else { return }
        let sensorDriven = Set(sensorLinks.compactMap { sensorID, machineID in
            sensor.sensor(id: sensorID)?.isConnected == true ? machineID : nil
        })
        let rooms = WebStatus.buildRooms(rooms: self.rooms, machinesByRoom: machinesByRoom, sensorDriven: sensorDriven)
        let signature = WebStatus.signature(rooms)
        let changed = signature != webLastSentSignature
        if !changed, let sent = webLastSentAt, t.timeIntervalSince(sent) < WebStatus.heartbeat { return }
        // 실패했을 때는 30초 뒤에 다시 시도
        if !changed, webLastError != nil, t.timeIntervalSince(webLastAttemptAt) < 30 { return }

        webSending = true
        webLastAttemptAt = t
        WebStatus.put(dbURL: url, rooms: rooms, updatedAt: t) { [weak self] error in
            guard let self else { return }
            self.webSending = false
            guard self.webShareOn else { return }
            self.webLastError = error
            if error == nil {
                self.webLastSentAt = t
                self.webLastSentSignature = signature
            }
        }
    }

    // MARK: - 안내 메시지

    func showMessage(_ text: String) {
        message = ToastMessage(serial: (message?.serial ?? 0) + 1, text: text)
    }

    // MARK: - 추천 기기 (지도)

    /// 지금 건물에서 가장 빨리 쓸 수 있는 세탁기: 빈 기기 → 없으면 가장 빨리 끝나는 기기
    func recommendedWasher() -> Machine? {
        let washers = machines.filter { $0.kind == .washer }
        if let free = washers
            .filter({ $0.displayState(at: now) == .available })
            .min(by: { ($0.floor, $0.number) < ($1.floor, $1.number) }) {
            return free
        }
        return washers
            .filter { $0.remainingSeconds(at: now) != nil }
            .min { ($0.remainingSeconds(at: now) ?? 0) < ($1.remainingSeconds(at: now) ?? 0) }
    }

    // MARK: - 다음 주 혼잡 예측

    /// 다음 주 월~일, 6시~24시를 2시간 단위로 나눈 혼잡도(0~1).
    /// 실제 서비스에서는 지난 몇 주의 사용 기록으로 계산하고, 프로토타입은 인터뷰에서 들은
    /// 패턴(밤 9시 이후·일요일 밤 붐빔, 오전 한산, 주말 낮 증가)으로 만든 예시 데이터예요.
    func forecast(roomID: String? = nil) -> WeekForecast {
        let room = roomID ?? selectedRoomID
        var cal = Calendar(identifier: .gregorian)
        cal.firstWeekday = 2
        let today = cal.startOfDay(for: Date())
        // 다음 월요일
        let weekday = cal.component(.weekday, from: today)        // 1=일 … 2=월
        let daysToMonday = (9 - weekday) % 7 == 0 ? 7 : (9 - weekday) % 7
        let monday = cal.date(byAdding: .day, value: daysToMonday, to: today) ?? today
        let dates = (0..<7).compactMap { cal.date(byAdding: .day, value: $0, to: monday) }
        let slotStarts = [6, 8, 10, 12, 14, 16, 18, 20, 22]
        let hourBase: [Double] = [0.10, 0.22, 0.28, 0.34, 0.33, 0.40, 0.55, 0.82, 0.92]
        let epochDay = UInt64(max(0, monday.timeIntervalSince1970 / 86400))
        var rng = SeededGenerator(seed: UInt64(truncatingIfNeeded: LaundryStore.stableHash(room)) &+ epochDay)
        let busy: [[Double]] = dates.enumerated().map { dayIndex, _ in
            slotStarts.enumerated().map { i, h in
                var v = hourBase[i]
                switch dayIndex {
                case 4: v *= 0.7                                  // 금
                case 5: v *= 0.8; if (10...16).contains(h) { v += 0.30 }  // 토
                case 6: if (10...16).contains(h) { v += 0.25 }; if h >= 18 { v *= 1.15 }  // 일
                default: break
                }
                v += Double(Int.random(in: 0...16, using: &rng) - 8) / 100
                return min(max(v, 0.05), 1)
            }
        }
        return WeekForecast(dates: dates, slotStarts: slotStarts, busy: busy)
    }

    // MARK: - 실제 진동 센서와 연결

    /// 센서를 기기에 연결 (nil이면 연결 해제). 기기 하나에는 센서 하나만.
    func linkSensor(_ unit: SensorUnit, to machineID: UUID?) {
        if let machineID {
            for (other, linked) in sensorLinks where linked == machineID && other != unit.id {
                sensorLinks[other] = nil
            }
        }
        sensorLinks[unit.id] = machineID
        // 지금 단계를 바로 반영
        if machineID != nil { applySensorPhase(unit, unit.phase, previous: .idle) }
    }

    func linkedMachineID(of unit: SensorUnit) -> UUID? { sensorLinks[unit.id] }

    /// 이 기기에 연결된 센서 (연결이 끊긴 센서도 포함)
    func sensorFor(_ machine: Machine) -> SensorUnit? {
        guard let sensorID = sensorLinks.first(where: { $0.value == machine.id })?.key else { return nil }
        return sensor.sensor(id: sensorID)
    }

    func isSensorLinked(_ machine: Machine) -> Bool { sensorLinks.values.contains(machine.id) }

    /// 센서가 판단한 상태 → 기기 상태 + 세탁 끝 푸시 알림
    private func applySensorPhase(_ unit: SensorUnit, _ phase: WashPhase, previous: WashPhase) {
        let id = sensorLinks[unit.id]
        let m = id.flatMap { machine(id: $0) }
        let t = Date()
        switch phase {
        case .running:
            guard let id, m != nil, !previous.isActive else { return }
            // 진동이 2분(startSec) 이어진 뒤에 판단하므로 시작 시각은 그만큼 앞으로.
            // 끝나는 시각은 처음 진동부터 기본 50분 (마지막 탈수를 찾으면 그때 고침)
            let startedAt = t.addingTimeInterval(-Double(sensor.settings.startSec))
            update(id) {
                $0.status = .running(startedAt: startedAt, endsAt: startedAt.addingTimeInterval(WashCourse.sensor.seconds), course: .sensor)
                $0.lastRemindedAt = nil
            }
        case .finalSpin:
            break // applyFinalSpin에서 처리
        case .done:
            // 진동이 멈추면 무조건 푸시 알림
            let name = m?.name ?? "세탁기"
            let place = id.map { "\(roomName(of: $0)) " } ?? ""
            if let id { cancelNotify(id) }
            NotificationManager.shared.sendNow(
                title: "\(name) 세탁이 끝났어요",
                body: "\(place)\(name) 진동이 멈췄어요. 빨래를 꺼내 주세요."
            )
            if let id, let m {
                update(id) { $0.status = .pickup(since: t, course: m.course ?? .sensor) }
            }
        case .idle:
            break
        }
        now = t
    }

    /// 마지막 탈수 시작: 남은 시간을 짧게 고치고 사용자에게 "곧 끝나요" 알림
    private func applyFinalSpin(_ unit: SensorUnit, minutesLeft: Int) {
        guard let id = sensorLinks[unit.id], let m = machine(id: id) else { return }
        let t = Date()
        var startedAt = t
        if case .running(let s, _, _) = m.status { startedAt = s }
        let course = m.course ?? .sensor
        update(id) {
            $0.status = .running(startedAt: startedAt, endsAt: t.addingTimeInterval(Double(minutesLeft) * 60), course: course)
        }
        NotificationManager.shared.sendNow(
            title: "\(m.name) 곧 끝나요",
            body: "\(roomName(of: id)) \(m.name) 마지막 탈수가 시작됐어요. 약 \(minutesLeft)분 뒤 세탁이 끝나요."
        )
        showMessage("마지막 탈수 감지 → 약 \(minutesLeft)분 뒤 끝나요")
        now = t
    }

    // MARK: - 내부 로직

    private func cancelNotify(_ id: UUID) {
        notifyMachineIDs.remove(id)
        NotificationManager.shared.cancel(id: id.uuidString)
    }

    private func update(_ id: UUID, _ change: (inout Machine) -> Void) {
        for (roomID, list) in machinesByRoom {
            if let index = list.firstIndex(where: { $0.id == id }) {
                var newList = list
                change(&newList[index])
                machinesByRoom[roomID] = newList
                return
            }
        }
    }

    /// 1초마다 호출: 시간 갱신 + 상태 변화 시뮬레이션
    private func tick() {
        now = Date()
        var freed: [Machine] = []

        // 연결된 센서가 상태를 정하는 기기들
        let sensorDrivenIDs = Set(sensorLinks.compactMap { sensorID, machineID in
            sensor.sensor(id: sensorID)?.isConnected == true ? machineID : nil
        })

        for (roomID, list) in machinesByRoom {
            var newList = list
            var changed = false
            for i in newList.indices {
                if sensorDrivenIDs.contains(newList[i].id) {
                    // 센서가 아직 돌고 있다고 하면 끝나지 않게 예상 종료 시각을 미룸
                    if case .running(let startedAt, let endsAt, let course) = newList[i].status,
                       endsAt <= now.addingTimeInterval(60) {
                        newList[i].status = .running(startedAt: startedAt, endsAt: now.addingTimeInterval(60), course: course)
                        changed = true
                    }
                    continue
                }
                switch newList[i].status {
                case .running(_, let endsAt, let course) where endsAt <= now:
                    newList[i].status = .pickup(since: endsAt, course: course)
                    notifyMachineIDs.remove(newList[i].id)
                    changed = true
                case .pickup(let since, _) where !newList[i].startedByMe
                    && now.timeIntervalSince(since) >= simulatedPickupDelay:
                    newList[i].status = .available
                    newList[i].lastRemindedAt = nil
                    freed.append(newList[i])
                    changed = true
                default:
                    break
                }
            }
            if changed { machinesByRoom[roomID] = newList }
        }

        for m in freed { machineBecameFree(m) }
        publishWebIfNeeded()
    }

    /// 기기가 비었을 때: 빈 세탁기 알림
    private func machineBecameFree(_ machine: Machine) {
        guard machine.kind == .washer,
              let roomID = roomID(of: machine.id) else { return }
        let roomName = rooms.first { $0.id == roomID }?.name ?? "세탁실"

        if notifyWhenFree && roomID == selectedRoomID {
            NotificationManager.shared.sendNow(
                title: "빈 세탁기가 생겼어요",
                body: "\(roomName) \(machine.name)을 지금 쓸 수 있어요."
            )
        }
    }

    private func roomID(of machineID: UUID) -> String? {
        machinesByRoom.first { $0.value.contains { $0.id == machineID } }?.key
    }

    // MARK: - 예시 데이터 (건물마다 3개 층 × 세탁기 2대 + 건조기 1대, 건조기는 지금 숨김)

    private static func sampleMachines(roomIndex: Int, now: Date, rng: inout SeededGenerator) -> [Machine] {
        var list: [Machine] = []
        for floor in 1...3 {
            for number in 1...2 {
                list.append(Machine(floor: floor, number: number, kind: .washer,
                                    status: washerStatus(now: now, rng: &rng)))
            }
            // 건조기는 진동으로 탐지하기 어려워 앱에서 숨김 (showDryers). 숨겨도 난수 순서는 그대로 유지
            let dryer = Machine(floor: floor, number: 1, kind: .dryer,
                                status: dryerStatus(now: now, rng: &rng))
            if showDryers { list.append(dryer) }
        }
        // 시연용: 모든 건물의 2층 세탁기2는 끝난 지 3분이 넘은 수거 대기 상태
        let overdueMinutes = Double(4 + roomIndex % 4)
        if let demo = list.firstIndex(where: { $0.floor == 2 && $0.number == 2 && $0.kind == .washer }) {
            list[demo].status = .pickup(since: now.addingTimeInterval(-overdueMinutes * 60),
                                        course: WashCourse.washerCourses[roomIndex % 4])
        }
        return list
    }

    private static func running(_ course: WashCourse, minutesLeft: Double, now: Date) -> MachineStatus {
        let endsAt = now.addingTimeInterval(minutesLeft * 60)
        return .running(startedAt: endsAt.addingTimeInterval(-course.seconds), endsAt: endsAt, course: course)
    }

    private static func washerStatus(now: Date, rng: inout SeededGenerator) -> MachineStatus {
        let course = WashCourse.washerCourses.randomElement(using: &rng) ?? .standard
        switch Int.random(in: 0..<10, using: &rng) {
        case 0, 1, 2:
            return .available
        case 3, 4, 5, 6:
            return running(course, minutesLeft: Double(Int.random(in: 8...Int(course.minutes) - 2, using: &rng)), now: now)
        case 7, 8:
            return running(course, minutesLeft: Double(Int.random(in: 1...4, using: &rng)), now: now)
        default:
            return .pickup(since: now.addingTimeInterval(-Double(Int.random(in: 0...1, using: &rng)) * 60), course: course)
        }
    }

    private static func dryerStatus(now: Date, rng: inout SeededGenerator) -> MachineStatus {
        switch Int.random(in: 0..<10, using: &rng) {
        case 0, 1, 2, 3:
            return running(.dryStandard, minutesLeft: Double(Int.random(in: 3...45, using: &rng)), now: now)
        case 4, 5, 6, 7:
            return .available
        case 8:
            return .broken
        default:
            return .pickup(since: now.addingTimeInterval(-60), course: .dryStandard)
        }
    }
}

/// 즐겨찾기 목록의 한 줄 (어느 건물의 어떤 기기인지)
struct FavoriteItem: Identifiable {
    let room: LaundryRoom
    let machine: Machine
    var id: UUID { machine.id }
}

/// 화면 아래에 잠깐 띄우는 안내 메시지
struct ToastMessage: Equatable {
    let serial: Int
    let text: String
}

/// 다음 주 혼잡 예측 결과. busy[요일][시간대] = 0(한산) ~ 1(붐빔)
struct WeekForecast {
    let dates: [Date]
    let slotStarts: [Int]
    let busy: [[Double]]

    private static let dayNames = ["월", "화", "수", "목", "금", "토", "일"]

    func dayLabel(_ day: Int) -> String { WeekForecast.dayNames[day] }

    func dateLabel(_ day: Int) -> String {
        let c = Calendar(identifier: .gregorian).dateComponents([.month, .day], from: dates[day])
        return "\(c.month ?? 0)/\(c.day ?? 0)"
    }

    func slotLabel(_ slot: Int) -> String { "\(slotStarts[slot])~\(slotStarts[slot] + 2)시" }

    /// 예상 대기 시간(분)
    func waitMinutes(_ day: Int, _ slot: Int) -> Int {
        let v = busy[day][slot]
        return v < 0.35 ? 0 : Int(v * v * 45)
    }

    func levelLabel(_ v: Double) -> String {
        v < 0.35 ? "한산" : (v < 0.65 ? "보통" : "붐빔")
    }

    private var cells: [(Int, Int)] {
        dates.indices.flatMap { d in slotStarts.indices.map { (d, $0) } }
    }

    /// (요일, 시간대) 중 가장 붐비는 칸
    var busiest: (Int, Int) { cells.max { busy[$0.0][$0.1] < busy[$1.0][$1.1] } ?? (0, 0) }

    /// 8시~22시 사이에서 가장 한산한 칸
    var quietest: (Int, Int) {
        cells.filter { (8...20).contains(slotStarts[$0.1]) }
            .min { busy[$0.0][$0.1] < busy[$1.0][$1.1] } ?? (0, 0)
    }

    var rangeLabel: String { "\(dateLabel(0))~\(dateLabel(6))" }
}
