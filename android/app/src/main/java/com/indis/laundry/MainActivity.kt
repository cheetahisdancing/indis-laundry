package com.indis.laundry

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

class MainActivity : ComponentActivity() {

    private val store: LaundryStore by viewModels()

    private var afterPermission: (() -> Unit)? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // 허용하지 않아도 동작(예: 알림 예약 표시)은 그대로 진행
            afterPermission?.invoke()
            afterPermission = null
        }

    /** 알림 권한이 필요하면 먼저 물어본 뒤 action 실행 (Android 13+) */
    private fun withNotificationPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || Notifier(this).hasPermission()) {
            action()
        } else {
            afterPermission = action
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Google 코드 스캐너로 세탁기 QR 찍기 (카메라 권한 없이 동작) */
    private fun scanQr() {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
        GmsBarcodeScanning.getClient(this, options)
            .startScan()
            .addOnSuccessListener { barcode -> store.openFromQr(barcode.rawValue) }
            .addOnFailureListener {
                store.showMessage("QR 스캐너를 열 수 없어요. 휴대폰 기본 카메라로 QR을 찍어 보세요.")
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        if (savedInstanceState == null) handleLink(intent)
        val actions = AppActions(::withNotificationPermission, ::scanQr)
        setContent {
            IndisTheme {
                IndisApp(store, actions)
            }
        }
    }

    /** 휴대폰 카메라로 QR을 찍어 indis:// 링크로 들어왔을 때 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLink(intent)
    }

    private fun handleLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "indis") store.openFromQr(data.toString())
    }
}
