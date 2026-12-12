package com.indis.laundry

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 화면 목록 */
enum class Screen { HOME, MAP, FORECAST, SENSOR }

/** 화면에서 휴대폰 기능을 쓸 때 필요한 동작 (MainActivity가 채워 줌) */
class AppActions(
    /** 알림 권한이 필요하면 먼저 물어본 뒤 실행 */
    val withNotificationPermission: (() -> Unit) -> Unit,
    /** 카메라로 세탁기 QR 스캔 */
    val scanQr: () -> Unit,
    /** 블루투스 권한·켜기를 확인한 뒤 실행 */
    val withBluetooth: (() -> Unit) -> Unit,
)

@Composable
fun IndisApp(store: LaundryStore, actions: AppActions) {
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var selectedMachineId by rememberSaveable { mutableStateOf<String?>(null) }
    val open: (String) -> Unit = { selectedMachineId = it }
    val back: () -> Unit = { screen = Screen.HOME }

    // QR 스캔이나 링크로 들어온 기기 열기
    val requested = store.requestedMachineId
    LaunchedEffect(requested) {
        if (requested != null) {
            selectedMachineId = requested
            store.consumeRequest()
        }
    }

    // 안내 메시지
    val context = LocalContext.current
    val message = store.message
    LaunchedEffect(message) {
        message?.let { Toast.makeText(context, it.text, Toast.LENGTH_LONG).show() }
    }

    BackHandler(enabled = screen != Screen.HOME) { back() }

    when (screen) {
        Screen.HOME -> HomeScreen(store, actions, onOpenMachine = open, onNavigate = { screen = it })
        Screen.MAP -> MapScreen(store, onOpenMachine = open, onBack = back)
        Screen.FORECAST -> ForecastScreen(store, onBack = back)
        Screen.SENSOR -> SensorScreen(store, actions, onBack = back)
    }

    selectedMachineId?.let { id ->
        MachineDetailSheet(
            store = store,
            machineId = id,
            actions = actions,
            onDismiss = { selectedMachineId = null },
        )
    }
}

/** 뒤로 가기 버튼이 있는 위쪽 막대 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubScreenTopBar(title: String, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(title, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Palette.ink) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                SvgIcon(R.drawable.ic_back, 24.dp, Palette.ink, contentDescription = "뒤로")
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Palette.background),
    )
}
