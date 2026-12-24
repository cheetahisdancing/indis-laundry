import CoreBluetooth
import Foundation

/// 연결 상태
enum LinkStatus: String {
    case off
    case scanning
    case connecting
    case connected

    var label: String {
        switch self {
        case .off: return "연결 안 됨"
        case .scanning: return "센서 찾는 중…"
        case .connecting: return "연결 중…"
        case .connected: return "연결됨"
        }
    }
}

/// ESP32 센서들("INDIS"로 시작하는 이름)과 블루투스 저전력(BLE)으로 연결해서 패킷을 받음 (안드로이드 SensorLink.kt와 같은 역할).
/// 센서 여러 대에 동시에 연결할 수 있음: 검색하는 동안 찾은 센서마다 따로 연결하고, 센서는 peripheral.identifier로 구분.
/// 모든 콜백은 메인 스레드에서 호출됨.
final class SensorLink: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
    static let deviceNamePrefix = "INDIS"
    static let serviceUUID = CBUUID(string: "6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    static let txUUID = CBUUID(string: "6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
    /// 한 번 검색하는 시간. 이 동안 찾은 센서에 모두 연결
    static let scanSeconds: TimeInterval = 10

    /// 검색 시작/끝 (검색 중인지, 안내 메시지)
    var onScanning: ((Bool, String?) -> Void)?
    /// 센서 한 대의 연결 상태 (id, 이름, 상태, 안내 메시지)
    var onSensorStatus: ((UUID, String, LinkStatus, String?) -> Void)?
    /// (센서 id, 문 열림, [x0, y0, z0, x1, y1, z1, ...] mV)
    var onPacket: ((UUID, Bool, [Int]) -> Void)?

    private(set) var scanning = false
    private var central: CBCentralManager?
    /// 연결 중이거나 연결된 센서
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var names: [UUID: String] = [:]
    /// 사용자가 직접 끊은 센서 (끊김 안내를 띄우지 않으려고)
    private var userStopped: Set<UUID> = []
    private var wantsScan = false
    private var foundThisScan = 0
    private var scanTimeout: DispatchWorkItem?

    /// 센서 찾기: scanSeconds 동안 찾은 인디스 센서에 모두 연결 (이미 연결된 센서는 그대로)
    func startScan() {
        guard !scanning else { return }
        wantsScan = true
        if central == nil {
            // 처음 만들 때 블루투스 권한을 물어봄. 켜지면 centralManagerDidUpdateState에서 검색 시작
            central = CBCentralManager(delegate: self, queue: nil)
            setScanning(true, nil)
        } else {
            beginScan()
        }
    }

    func stopScan() {
        wantsScan = false
        scanTimeout?.cancel()
        central?.stopScan()
        if scanning { setScanning(false, nil) }
    }

    /// 센서 한 대 연결 끊기
    func disconnect(_ id: UUID) {
        guard let p = peripherals.removeValue(forKey: id) else { return }
        userStopped.insert(id)
        central?.cancelPeripheralConnection(p)
        onSensorStatus?(id, names[id] ?? "센서", .off, nil)
    }

    /// 검색 멈추고 모든 센서 연결 끊기
    func disconnectAll() {
        stopScan()
        for id in Array(peripherals.keys) { disconnect(id) }
    }

    private func beginScan() {
        guard let central else { return }
        switch central.state {
        case .poweredOn:
            foundThisScan = 0
            setScanning(true, nil)
            central.scanForPeripherals(withServices: nil,
                                       options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
            scanTimeout?.cancel()
            let work = DispatchWorkItem { [weak self] in
                guard let self, self.scanning else { return }
                self.central?.stopScan()
                self.wantsScan = false
                let message: String?
                if self.peripherals.isEmpty {
                    message = "센서를 찾지 못했어요. ESP32 전원과 거리를 확인해 주세요."
                } else if self.foundThisScan == 0 {
                    message = "새 센서는 찾지 못했어요"
                } else {
                    message = nil
                }
                self.setScanning(false, message)
            }
            scanTimeout = work
            DispatchQueue.main.asyncAfter(deadline: .now() + Self.scanSeconds, execute: work)
        case .unauthorized:
            wantsScan = false
            setScanning(false, "설정 → 인디스에서 블루투스 권한을 허용해 주세요")
        case .poweredOff:
            wantsScan = false
            setScanning(false, "블루투스를 켜 주세요")
        case .unsupported:
            wantsScan = false
            setScanning(false, "이 기기는 블루투스 저전력을 지원하지 않아요 (시뮬레이터 포함)")
        default:
            break // 아직 준비 중 → 상태가 바뀌면 다시 호출됨
        }
    }

    // MARK: - CBCentralManagerDelegate

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state == .poweredOn {
            if wantsScan { beginScan() }
        } else if central.state == .unauthorized || central.state == .unsupported {
            if wantsScan { beginScan() }
        } else if central.state == .poweredOff {
            if wantsScan { beginScan() }
            // 블루투스가 꺼지면 모든 센서가 끊김
            for (id, _) in peripherals {
                onSensorStatus?(id, names[id] ?? "센서", .off, "블루투스가 꺼졌어요")
            }
            peripherals.removeAll()
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        let advertised = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? peripheral.name
        let uuids = advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID] ?? []
        let isIndis = advertised?.hasPrefix(Self.deviceNamePrefix) == true || uuids.contains(Self.serviceUUID)
        let id = peripheral.identifier
        guard scanning, isIndis, peripherals[id] == nil else { return }
        let name = advertised ?? names[id] ?? "INDIS"
        names[id] = name
        userStopped.remove(id)
        foundThisScan += 1
        peripherals[id] = peripheral   // 연결이 끝날 때까지 붙잡고 있어야 함
        peripheral.delegate = self
        onSensorStatus?(id, name, .connecting, nil)
        central.connect(peripheral)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        peripheral.discoverServices([Self.serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        let id = peripheral.identifier
        peripherals.removeValue(forKey: id)
        onSensorStatus?(id, names[id] ?? "센서", .off, "\(names[id] ?? "센서")에 연결하지 못했어요")
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        let id = peripheral.identifier
        guard peripherals.removeValue(forKey: id) != nil else { return } // 직접 끊은 센서는 disconnect에서 처리함
        if !userStopped.contains(id) {
            onSensorStatus?(id, names[id] ?? "센서", .off, "\(names[id] ?? "센서") 센서 연결이 끊겼어요")
        }
    }

    // MARK: - CBPeripheralDelegate

    private func rejectNotIndis(_ peripheral: CBPeripheral) {
        let id = peripheral.identifier
        peripherals.removeValue(forKey: id)
        userStopped.insert(id)
        central?.cancelPeripheralConnection(peripheral)
        onSensorStatus?(id, names[id] ?? "센서", .off, "\(names[id] ?? "이 기기")은(는) 인디스 센서가 아니에요")
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard let service = peripheral.services?.first(where: { $0.uuid == Self.serviceUUID }) else {
            rejectNotIndis(peripheral)
            return
        }
        peripheral.discoverCharacteristics([Self.txUUID], for: service)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard let ch = service.characteristics?.first(where: { $0.uuid == Self.txUUID }) else {
            rejectNotIndis(peripheral)
            return
        }
        peripheral.setNotifyValue(true, for: ch)
        let id = peripheral.identifier
        onSensorStatus?(id, names[id] ?? "INDIS", .connected, nil)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard let data = characteristic.value, peripherals[peripheral.identifier] != nil else { return }
        handle(peripheral.identifier, [UInt8](data))
    }

    /// 패킷: [0]=0xA5, [1]=순번, [2]=문(1=자석 붙음=닫힘), [3]=샘플 수 N, [4...]=N×(X,Y,Z) uint16 리틀엔디언
    /// 센서는 자석이 붙으면(문 닫힘) 1을 보냄. 이 값을 반대로 읽어 1을 닫힘으로 볼지. 문이 반대로 보이면 이 값을 바꾸세요.
    private let invertDoor = true

    private func handle(_ id: UUID, _ bytes: [UInt8]) {
        guard bytes.count >= 4, bytes[0] == 0xA5 else { return }
        // 지금 센서는 자석이 붙었을 때(문 닫힘) 1을 보내서, 앱에서 반대로 읽어요.
        let door = (bytes[2] == 1) != invertDoor
        let n = Int(bytes[3])
        guard bytes.count >= 4 + n * 6 else { return }
        var samples = [Int](repeating: 0, count: n * 3)
        for i in 0..<(n * 3) {
            samples[i] = Int(bytes[4 + i * 2]) | (Int(bytes[5 + i * 2]) << 8)
        }
        onPacket?(id, door, samples)
    }

    private func setScanning(_ on: Bool, _ message: String?) {
        scanning = on
        onScanning?(on, message)
    }
}
