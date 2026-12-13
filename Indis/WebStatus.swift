import Foundation

/// 앱이 없는 사람도 세탁기 QR을 찍으면 웹에서 현황을 보게 하는 부분 (안드로이드 WebStatus.kt와 같음).
///
/// 흐름: 세탁실 센서와 연결된 '중계 휴대폰'의 인디스 앱 → (Wi-Fi/LTE) → Firebase Realtime Database
///       → 웹 페이지(docs/, GitHub Pages)가 10초마다 읽어서 보여줌.
enum WebStatus {
    /// 웹 현황 페이지 주소 (GitHub Pages, 끝에 / 포함). QR에 이 주소가 들어가요
    static let webBaseURL = "https://cheetahisdancing.github.io/indis-laundry/"

    /// Firebase Realtime Database 기본 주소. 비워 두면 앱의 '진동 센서 → 웹 현황 중계'에서 입력
    static let defaultDBURL = ""

    /// 바뀐 게 있어도 이 간격보다 자주 보내지 않음
    static let minInterval: TimeInterval = 5
    /// 바뀐 게 없어도 이 간격마다 '살아 있음'을 보냄
    static let heartbeat: TimeInterval = 60

    struct Target {
        let roomID: String
        let floor: Int
        let kind: MachineKind
        let number: Int
    }

    /// 기기 키: "1-washer-2" (층-종류-번호)
    static func machineKey(_ m: Machine) -> String { "\(m.floor)-\(m.kind.rawValue)-\(m.number)" }

    /// 세탁기 QR에 넣을 웹 주소
    static func webURL(roomID: String, machine: Machine) -> String {
        "\(webBaseURL)?r=\(roomID)&m=\(machineKey(machine))"
    }

    /// 웹 주소 QR이면 (건물, 층, 종류, 번호)
    static func parseWebURL(_ url: URL) -> Target? {
        guard url.scheme == "https", url.host == URL(string: webBaseURL)?.host,
              let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems,
              let roomID = items.first(where: { $0.name == "r" })?.value,
              let key = items.first(where: { $0.name == "m" })?.value else { return nil }
        let parts = key.split(separator: "-").map(String.init)
        guard parts.count == 3, let floor = Int(parts[0]), let kind = MachineKind(rawValue: parts[1]),
              let number = Int(parts[2]) else { return nil }
        return Target(roomID: roomID, floor: floor, kind: kind, number: number)
    }

    /// 입력한 주소를 정리 (끝의 / 와 .json 제거). https가 아니면 nil
    static func normalizeDBURL(_ raw: String) -> String? {
        var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.hasSuffix(".json") { s.removeLast(5) }
        while s.hasSuffix("/") { s.removeLast() }
        guard s.hasPrefix("https://"), s.count > "https://".count else { return nil }
        return s
    }

    private static func millis(_ date: Date) -> Int64 { Int64(date.timeIntervalSince1970 * 1000) }

    /// 웹에 올릴 건물별 현황 (updatedAt 제외)
    static func buildRooms(rooms: [LaundryRoom], machinesByRoom: [String: [Machine]],
                           sensorDriven: Set<UUID>) -> [String: Any] {
        var out: [String: Any] = [:]
        for room in rooms {
            var machines: [String: Any] = [:]
            for m in machinesByRoom[room.id] ?? [] {
                var o: [String: Any] = [
                    "floor": m.floor,
                    "kind": m.kind.rawValue,
                    "number": m.number,
                    "name": m.name,
                    "sensor": sensorDriven.contains(m.id),
                ]
                switch m.status {
                case .available:
                    o["state"] = "available"
                case .broken:
                    o["state"] = "broken"
                case .running(let startedAt, let endsAt, let course):
                    o["state"] = "running"
                    o["startedAt"] = millis(startedAt)
                    o["endsAt"] = millis(endsAt)
                    o["course"] = course.name
                case .pickup(let since, let course):
                    o["state"] = "pickup"
                    o["since"] = millis(since)
                    if let course { o["course"] = course.name }
                }
                machines[machineKey(m)] = o
            }
            out[room.id] = ["name": room.name, "machines": machines]
        }
        return out
    }

    /// 비교용 문자열 (키 순서 고정)
    static func signature(_ rooms: [String: Any]) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: rooms, options: [.sortedKeys]) else { return "" }
        return String(decoding: data, as: UTF8.self)
    }

    /// {dbURL}/status.json 에 PUT. 끝나면 메인 스레드에서 completion(실패 이유 또는 nil)
    static func put(dbURL: String, rooms: [String: Any], updatedAt: Date,
                    completion: @escaping (String?) -> Void) {
        let ms = millis(updatedAt)
        var withTime: [String: Any] = [:]
        for (id, value) in rooms {
            var room = value as? [String: Any] ?? [:]
            room["updatedAt"] = ms
            withTime[id] = room
        }
        let body: [String: Any] = ["updatedAt": ms, "rooms": withTime]
        guard let url = URL(string: "\(dbURL)/status.json"),
              let data = try? JSONSerialization.data(withJSONObject: body) else {
            completion("주소가 올바르지 않아요")
            return
        }
        var request = URLRequest(url: url, timeoutInterval: 10)
        request.httpMethod = "PUT"
        request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        request.httpBody = data
        URLSession.shared.dataTask(with: request) { _, response, error in
            let message: String?
            if error != nil {
                message = "인터넷 연결을 확인해 주세요"
            } else {
                let code = (response as? HTTPURLResponse)?.statusCode ?? 0
                switch code {
                case 200..<300: message = nil
                case 401, 403: message = "서버가 거절했어요 (권한 규칙 확인, \(code))"
                case 404: message = "주소를 찾을 수 없어요 (404)"
                default: message = "서버 오류 (\(code))"
                }
            }
            DispatchQueue.main.async { completion(message) }
        }.resume()
    }
}
