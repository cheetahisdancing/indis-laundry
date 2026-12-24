package com.indis.laundry

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.UUID

/** 연결 상태 */
enum class LinkStatus(val label: String) {
    OFF("연결 안 됨"),
    SCANNING("센서 찾는 중…"),
    CONNECTING("연결 중…"),
    CONNECTED("연결됨"),
}

/**
 * ESP32 센서들("INDIS"로 시작하는 이름)과 블루투스 저전력(BLE)으로 연결해서 패킷을 받음.
 * 센서 여러 대에 동시에 연결할 수 있음: 검색하는 동안 찾은 센서마다 따로 연결하고, 센서는 주소(id)로 구분.
 * 모든 콜백은 메인 스레드에서 호출됨.
 */
@SuppressLint("MissingPermission") // 권한은 MainActivity에서 먼저 확인
class SensorLink(context: Context, private val listener: Listener) {

    interface Listener {
        /** 검색 시작/끝. message는 사용자에게 보여줄 안내 (없으면 null) */
        fun onScanning(scanning: Boolean, message: String?)
        /** 센서 한 대의 연결 상태 (id = 블루투스 주소) */
        fun onSensorStatus(id: String, name: String, status: LinkStatus, message: String?)
        /** samples = [x0, y0, z0, x1, y1, z1, ...] (mV) */
        fun onPacket(id: String, doorOpen: Boolean, samples: IntArray)
    }

    private val context = context.applicationContext
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    /** 연결 중이거나 연결된 센서 (주소 → GATT). 메인 스레드에서만 사용 */
    private val gatts = HashMap<String, BluetoothGatt>()
    private val names = HashMap<String, String>()
    /** 사용자가 직접 끊은 센서 (끊김 안내를 띄우지 않으려고) */
    private val userStopped = HashSet<String>()

    var scanning = false
        private set

    fun isBluetoothOn(): Boolean = manager?.adapter?.isEnabled == true

    /** 센서 찾기: SCAN_MILLIS 동안 찾은 인디스 센서에 모두 연결 (이미 연결된 센서는 그대로) */
    fun startScan() {
        if (scanning) return
        val scanner = manager?.adapter?.bluetoothLeScanner
        if (scanner == null || !isBluetoothOn()) {
            listener.onScanning(false, "블루투스를 켜 주세요")
            return
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(null, settings, scanCallback)
            scanning = true
            foundThisScan = 0
            listener.onScanning(true, null)
            main.postDelayed(scanTimeout, SCAN_MILLIS)
        } catch (e: SecurityException) {
            listener.onScanning(false, "블루투스 권한이 필요해요")
        }
    }

    fun stopScan() {
        main.removeCallbacks(scanTimeout)
        if (!scanning) return
        scanning = false
        try {
            manager?.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
        }
        listener.onScanning(false, null)
    }

    /** 센서 한 대 연결 끊기 */
    fun disconnect(id: String) {
        val g = gatts.remove(id) ?: return
        userStopped += id
        g.disconnect()
        g.close()
        listener.onSensorStatus(id, names[id] ?: id, LinkStatus.OFF, null)
    }

    /** 검색 멈추고 모든 센서 연결 끊기 */
    fun disconnectAll() {
        stopScan()
        gatts.keys.toList().forEach { disconnect(it) }
    }

    private var foundThisScan = 0

    private val scanTimeout: Runnable = Runnable {
        if (!scanning) return@Runnable
        scanning = false
        try {
            manager?.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
        }
        val message = when {
            gatts.isEmpty() -> "센서를 찾지 못했어요. ESP32 전원과 거리를 확인해 주세요."
            foundThisScan == 0 -> "새 센서는 찾지 못했어요"
            else -> null
        }
        listener.onScanning(false, message)
    }

    private val scanCallback: ScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord
            val name = record?.deviceName ?: result.device.name
            val hasService = record?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
            if (name?.startsWith(DEVICE_NAME_PREFIX) != true && !hasService) return
            val device = result.device
            main.post { connect(device, name) }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                scanning = false
                main.removeCallbacks(scanTimeout)
                listener.onScanning(false, "블루투스 검색 실패 (코드 $errorCode)")
            }
        }
    }

    private fun connect(device: BluetoothDevice, advertisedName: String?) {
        val id = device.address
        if (!scanning || gatts.containsKey(id)) return
        val name = advertisedName ?: names[id] ?: device.name ?: id
        names[id] = name
        userStopped -= id
        foundThisScan++
        listener.onSensorStatus(id, name, LinkStatus.CONNECTING, null)
        gatts[id] = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun nameOf(g: BluetoothGatt) = names[g.device.address] ?: g.device.address

    /** 모든 센서가 같이 쓰는 콜백 (g.device.address로 구분) */
    private val gattCallback: BluetoothGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            main.post {
                val id = g.device.address
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    // 한 패킷(64바이트)이 들어가도록 MTU를 늘린 뒤 서비스 찾기
                    if (!g.requestMtu(185)) g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    g.close()
                    if (gatts[id] === g) {
                        gatts.remove(id)
                        if (id !in userStopped) {
                            listener.onSensorStatus(id, nameOf(g), LinkStatus.OFF, "${nameOf(g)} 센서 연결이 끊겼어요")
                        }
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, statusCode: Int) {
            main.post { g.discoverServices() }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            main.post {
                val id = g.device.address
                if (gatts[id] !== g) return@post
                val ch = g.getService(SERVICE_UUID)?.getCharacteristic(TX_UUID)
                if (ch == null) {
                    gatts.remove(id)
                    userStopped += id
                    g.disconnect()
                    g.close()
                    listener.onSensorStatus(id, nameOf(g), LinkStatus.OFF, "${nameOf(g)}은(는) 인디스 센서가 아니에요")
                    return@post
                }
                g.setCharacteristicNotification(ch, true)
                val cccd = ch.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(cccd, value)
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = value
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(cccd)
                    }
                }
                listener.onSensorStatus(id, nameOf(g), LinkStatus.CONNECTED, null)
            }
        }

        // Android 13 이상
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            handle(g.device.address, value)
        }

        // Android 12 이하
        @Deprecated("Android 12 이하용")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            @Suppress("DEPRECATION")
            ch.value?.let { handle(g.device.address, it.copyOf()) }
        }
    }

    /** 센서는 자석이 붙으면(문 닫힘) 1을 보냄. 이 값을 반대로 읽어 1을 닫힘으로 볼지. 문이 반대로 보이면 이 값을 바꾸세요. */
    private val INVERT_DOOR = true

    private fun handle(id: String, bytes: ByteArray) {
        if (bytes.size < 4 || bytes[0] != 0xA5.toByte()) return
        // 지금 센서는 자석이 붙었을 때(문 닫힘) 1을 보내서, 앱에서 반대로 읽어요.
        val door = (bytes[2].toInt() == 1) != INVERT_DOOR
        val n = bytes[3].toInt() and 0xFF
        if (bytes.size < 4 + n * 6) return
        val samples = IntArray(n * 3)
        for (i in 0 until n * 3) {
            val lo = bytes[4 + i * 2].toInt() and 0xFF
            val hi = bytes[5 + i * 2].toInt() and 0xFF
            samples[i] = lo or (hi shl 8)
        }
        main.post {
            // 끊은 뒤에 늦게 도착한 패킷은 버림
            if (gatts.containsKey(id)) listener.onPacket(id, door, samples)
        }
    }

    companion object {
        /** 센서 이름은 "INDIS" 또는 "INDIS-1A2B"처럼 시작함 */
        const val DEVICE_NAME_PREFIX = "INDIS"
        /** 한 번 검색하는 시간. 이 동안 찾은 센서에 모두 연결 */
        const val SCAN_MILLIS = 10_000L
        val SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val TX_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
