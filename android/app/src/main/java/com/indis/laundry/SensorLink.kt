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
 * ESP32 센서(이름 "INDIS")와 블루투스 저전력(BLE)으로 연결해서 패킷을 받음.
 * 모든 콜백은 메인 스레드에서 호출됨.
 */
@SuppressLint("MissingPermission") // 권한은 MainActivity에서 먼저 확인
class SensorLink(context: Context, private val listener: Listener) {

    interface Listener {
        fun onStatus(status: LinkStatus, message: String?)
        /** samples = [x0, y0, z0, x1, y1, z1, ...] (mV) */
        fun onPacket(doorOpen: Boolean, samples: IntArray)
    }

    private val context = context.applicationContext
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private var userStopped = false

    var status = LinkStatus.OFF
        private set

    fun isBluetoothOn(): Boolean = manager?.adapter?.isEnabled == true

    fun start() {
        if (status != LinkStatus.OFF) return
        val scanner = manager?.adapter?.bluetoothLeScanner
        if (scanner == null || !isBluetoothOn()) {
            setStatus(LinkStatus.OFF, "블루투스를 켜 주세요")
            return
        }
        userStopped = false
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(null, settings, scanCallback)
            scanning = true
            setStatus(LinkStatus.SCANNING, null)
            main.postDelayed(scanTimeout, 15_000)
        } catch (e: SecurityException) {
            setStatus(LinkStatus.OFF, "블루투스 권한이 필요해요")
        }
    }

    fun stop() {
        userStopped = true
        stopScan()
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        setStatus(LinkStatus.OFF, null)
    }

    private val scanTimeout = Runnable {
        if (status == LinkStatus.SCANNING) {
            stopScan()
            setStatus(LinkStatus.OFF, "센서를 찾지 못했어요. ESP32 전원과 거리를 확인해 주세요.")
        }
    }

    private fun stopScan() {
        main.removeCallbacks(scanTimeout)
        if (!scanning) return
        scanning = false
        try {
            manager?.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord
            val name = record?.deviceName ?: result.device.name
            val hasService = record?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
            if (name != DEVICE_NAME && !hasService) return
            main.post { connect(result.device) }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                scanning = false
                setStatus(LinkStatus.OFF, "블루투스 검색 실패 (코드 $errorCode)")
            }
        }
    }

    private fun connect(device: BluetoothDevice) {
        if (status != LinkStatus.SCANNING) return
        stopScan()
        setStatus(LinkStatus.CONNECTING, null)
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            main.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    // 한 패킷(64바이트)이 들어가도록 MTU를 늘린 뒤 서비스 찾기
                    if (!g.requestMtu(185)) g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    g.close()
                    if (gatt === g) gatt = null
                    if (!userStopped) setStatus(LinkStatus.OFF, "센서 연결이 끊겼어요")
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, statusCode: Int) {
            main.post { g.discoverServices() }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            main.post {
                val ch = g.getService(SERVICE_UUID)?.getCharacteristic(TX_UUID)
                if (ch == null) {
                    setStatus(LinkStatus.OFF, "인디스 센서가 아니에요")
                    g.disconnect()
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
                setStatus(LinkStatus.CONNECTED, null)
            }
        }

        // Android 13 이상
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            handle(value)
        }

        // Android 12 이하
        @Deprecated("Android 12 이하용")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            @Suppress("DEPRECATION")
            ch.value?.let { handle(it.copyOf()) }
        }
    }

    private fun handle(bytes: ByteArray) {
        if (bytes.size < 4 || bytes[0] != 0xA5.toByte()) return
        val door = bytes[2].toInt() == 1
        val n = bytes[3].toInt() and 0xFF
        if (bytes.size < 4 + n * 6) return
        val samples = IntArray(n * 3)
        for (i in 0 until n * 3) {
            val lo = bytes[4 + i * 2].toInt() and 0xFF
            val hi = bytes[5 + i * 2].toInt() and 0xFF
            samples[i] = lo or (hi shl 8)
        }
        main.post { listener.onPacket(door, samples) }
    }

    private fun setStatus(s: LinkStatus, message: String?) {
        status = s
        listener.onStatus(s, message)
    }

    companion object {
        const val DEVICE_NAME = "INDIS"
        val SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val TX_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
