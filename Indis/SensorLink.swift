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

/// ESP32 센서(이름 "INDIS")와 블루투스 저전력(BLE)으로 연결해서 패킷을 받음.
/// 모든 콜백은 메인 스레드에서 호출됨.
final class SensorLink: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
    static let deviceName = "INDIS"
    static let serviceUUID = CBUUID(string: "6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    static let txUUID = CBUUID(string: "6E400003-B5A3-F393-E0A9-E50E24DCCA9E")

    /// (상태, 안내 메시지)
    var onStatus: ((LinkStatus, String?) -> Void)?
    /// (문 열림, [x0, y0, z0, x1, y1, z1, ...] mV)
    var onPacket: ((Bool, [Int]) -> Void)?

    private(set) var status: LinkStatus = .off
    private var central: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var wantsScan = false
    private var userStopped = false
    private var scanTimeout: DispatchWorkItem?

    func start() {
        guard status == .off else { return }
        userStopped = false
        wantsScan = true
        if central == nil {
            // 처음 만들 때 블루투스 권한을 물어봄. 켜지면 centralManagerDidUpdateState에서 검색 시작
            central = CBCentralManager(delegate: self, queue: nil)
            setStatus(.scanning, nil)
        } else {
            beginScan()
        }
    }

    func stop() {
        userStopped = true
        wantsScan = false
        scanTimeout?.cancel()
        central?.stopScan()
        if let p = peripheral { central?.cancelPeripheralConnection(p) }
        peripheral = nil
        setStatus(.off, nil)
    }

    private func beginScan() {
        guard let central else { return }
        switch central.state {
        case .poweredOn:
            setStatus(.scanning, nil)
            central.scanForPeripherals(withServices: nil,
                                       options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
            scanTimeout?.cancel()
            let work = DispatchWorkItem { [weak self] in
                guard let self, self.status == .scanning else { return }
                self.central?.stopScan()
                self.wantsScan = false
                self.setStatus(.off, "센서를 찾지 못했어요. ESP32 전원과 거리를 확인해 주세요.")
            }
            scanTimeout = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 15, execute: work)
        case .unauthorized:
            wantsScan = false
            setStatus(.off, "설정 → 인디스에서 블루투스 권한을 허용해 주세요")
        case .poweredOff:
            wantsScan = false
            setStatus(.off, "블루투스를 켜 주세요")
        case .unsupported:
            wantsScan = false
            setStatus(.off, "이 기기는 블루투스 저전력을 지원하지 않아요 (시뮬레이터 포함)")
        default:
            break // 아직 준비 중 → 상태가 바뀌면 다시 호출됨
        }
    }

    // MARK: - CBCentralManagerDelegate

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if wantsScan && status != .connected && status != .connecting {
            beginScan()
        } else if central.state != .poweredOn && status != .off {
            peripheral = nil
            setStatus(.off, "블루투스가 꺼졌어요")
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        let name = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? peripheral.name
        let uuids = advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID] ?? []
        guard status == .scanning, name == Self.deviceName || uuids.contains(Self.serviceUUID) else { return }
        scanTimeout?.cancel()
        central.stopScan()
        wantsScan = false
        self.peripheral = peripheral
        peripheral.delegate = self
        setStatus(.connecting, nil)
        central.connect(peripheral)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        peripheral.discoverServices([Self.serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        self.peripheral = nil
        setStatus(.off, "센서에 연결하지 못했어요")
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        self.peripheral = nil
        if !userStopped { setStatus(.off, "센서 연결이 끊겼어요") }
    }

    // MARK: - CBPeripheralDelegate

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard let service = peripheral.services?.first(where: { $0.uuid == Self.serviceUUID }) else {
            setStatus(.off, "인디스 센서가 아니에요")
            central?.cancelPeripheralConnection(peripheral)
            return
        }
        peripheral.discoverCharacteristics([Self.txUUID], for: service)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard let ch = service.characteristics?.first(where: { $0.uuid == Self.txUUID }) else {
            setStatus(.off, "인디스 센서가 아니에요")
            central?.cancelPeripheralConnection(peripheral)
            return
        }
        peripheral.setNotifyValue(true, for: ch)
        setStatus(.connected, nil)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard let data = characteristic.value else { return }
        handle([UInt8](data))
    }

    /// 패킷: [0]=0xA5, [1]=순번, [2]=문(1=열림), [3]=샘플 수 N, [4...]=N×(X,Y,Z) uint16 리틀엔디언
    private func handle(_ bytes: [UInt8]) {
        guard bytes.count >= 4, bytes[0] == 0xA5 else { return }
        let door = bytes[2] == 1
        let n = Int(bytes[3])
        guard bytes.count >= 4 + n * 6 else { return }
        var samples = [Int](repeating: 0, count: n * 3)
        for i in 0..<(n * 3) {
            samples[i] = Int(bytes[4 + i * 2]) | (Int(bytes[5 + i * 2]) << 8)
        }
        onPacket?(door, samples)
    }

    private func setStatus(_ s: LinkStatus, _ message: String?) {
        status = s
        onStatus?(s, message)
    }
}
