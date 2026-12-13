package com.indis.laundry

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlin.math.ceil

/** 기기를 눌렀을 때 뜨는 상세 화면 (아래에서 올라오는 시트) */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MachineDetailSheet(
    store: LaundryStore,
    machineId: String,
    actions: AppActions,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val close: () -> Unit = {
        scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
    }
    val machine = store.machine(machineId)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color.White,
    ) {
        Column(Modifier.navigationBarsPadding()) {
            // 위쪽 줄: 즐겨찾기 별 · 닫기
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (machine != null) {
                    val favorite = store.isFavorite(machine)
                    IconButton(onClick = { store.toggleFavorite(machine) }) {
                        SvgIcon(
                            if (favorite) R.drawable.ic_star_fill else R.drawable.ic_star,
                            24.dp,
                            if (favorite) Palette.star else Palette.ink,
                            contentDescription = if (favorite) "즐겨찾기에서 빼기" else "즐겨찾기에 추가",
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = close) { Text("닫기", fontSize = 16.sp) }
            }

            if (machine == null) {
                Text(
                    "기기 정보를 찾을 수 없어요",
                    color = Palette.subtle,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(48.dp),
                    textAlign = TextAlign.Center,
                )
            } else {
                DetailContent(store, machine, actions.withNotificationPermission)
            }
        }
    }
}

@Composable
private fun DetailContent(
    store: LaundryStore,
    machine: Machine,
    withNotificationPermission: (() -> Unit) -> Unit,
) {
    val now = store.now
    val state = machine.displayState(now)
    val target = machine.progress(now) ?: if (state == DisplayState.AVAILABLE) 0f else 1f
    val ring by animateFloatAsState(target, tween(1000, easing = LinearEasing), label = "ring")
    var confirmBroken by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // 남은 시간 링
        Box(Modifier.size(168.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val stroke = 12.dp.toPx()
                val topLeft = Offset(stroke / 2, stroke / 2)
                val arcSize = Size(size.width - stroke, size.height - stroke)
                drawArc(state.color.copy(alpha = 0.15f), 0f, 360f, false, topLeft, arcSize, style = Stroke(stroke))
                if (ring > 0f) {
                    drawArc(
                        state.color, -90f, 360f * ring, false, topLeft, arcSize,
                        style = Stroke(stroke, cap = StrokeCap.Round),
                    )
                }
            }
            MachineIcon(machine.kind, state, 72.dp)
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(machine.name, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Palette.ink)
            Text(state.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = state.color)
            val course = machine.course
            if (course != null && state != DisplayState.AVAILABLE && state != DisplayState.BROKEN) {
                Text(
                    "${course.name} 코스 · ${course.minutes}분",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = Palette.ink,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Palette.mutedFill)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
            val left = machine.remainingMillis(now)
            if (left != null) {
                Text(
                    Machine.clockText(left),
                    style = TextStyle(
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Bold,
                        color = Palette.ink,
                        fontFeatureSettings = "tnum",
                    ),
                    modifier = Modifier.semantics { contentDescription = "남은 시간 ${Machine.minutesText(left)}" },
                )
                Text("남은 시간", fontSize = 13.sp, color = Palette.subtle)
            } else if (state == DisplayState.PICKUP) {
                Text(machine.statusText(now), fontSize = 15.sp, color = Palette.subtle)
            }
        }

        WatchersLine(store, machine)

        Actions(store, machine, state, withNotificationPermission) { confirmBroken = true }

        SensorPanel(store, machine, state)

        QrButton(store, machine)
    }

    if (confirmBroken) {
        AlertDialog(
            onDismissRequest = { confirmBroken = false },
            title = { Text("${machine.name}을 고장으로 신고할까요?", fontSize = 18.sp) },
            confirmButton = {
                TextButton(onClick = {
                    store.reportBroken(machine.id)
                    confirmBroken = false
                }) { Text("고장 신고", color = Palette.danger, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { confirmBroken = false }) { Text("취소") }
            },
            containerColor = Color.White,
        )
    }
}

@Composable
private fun Actions(
    store: LaundryStore,
    machine: Machine,
    state: DisplayState,
    withNotificationPermission: (() -> Unit) -> Unit,
    onReportBroken: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when (state) {
            DisplayState.AVAILABLE -> {
                Text("코스를 골라 사용을 시작하세요", fontSize = 13.sp, color = Palette.subtle)
                WashCourse.coursesFor(machine.kind).forEach { course ->
                    PrimaryButton(course.buttonLabel, R.drawable.ic_timer, filled = course.id != "demo") {
                        store.start(machine.id, course)
                    }
                }
            }

            DisplayState.RUNNING, DisplayState.SOON -> {
                val notifying = store.isNotifying(machine)
                PrimaryButton(
                    if (notifying) "알림 취소" else "끝나면 알림 받기",
                    R.drawable.ic_bell,
                    filled = !notifying,
                ) {
                    if (notifying) store.toggleNotify(machine)
                    else withNotificationPermission { store.toggleNotify(machine) }
                }
            }

            DisplayState.PICKUP -> {
                if (!machine.startedByMe) OwnerReminder(store, machine, withNotificationPermission)
                PrimaryButton("빨래 꺼냈어요", R.drawable.ic_my_laundry, filled = machine.startedByMe) {
                    store.markCollected(machine.id)
                }
            }

            DisplayState.BROKEN -> {
                PrimaryButton("수리 완료로 표시", R.drawable.ic_available, filled = false) {
                    store.markFixed(machine.id)
                }
            }
        }

        if (state != DisplayState.BROKEN) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onReportBroken),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SvgIcon(R.drawable.ic_broken, 18.dp, Palette.subtle)
                Spacer(Modifier.width(6.dp))
                Text("고장 신고", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Palette.subtle)
            }
        }
    }
}

/** 수거 대기 3분이 지나면 세탁물 주인에게 알림 보내기 */
@Composable
private fun OwnerReminder(
    store: LaundryStore,
    machine: Machine,
    withNotificationPermission: (() -> Unit) -> Unit,
) {
    val now = store.now
    val wait = machine.millisUntilRemindable(now)

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when {
            !machine.isPickupOverdue(now) -> Text(
                "끝난 지 3분이 지나면 세탁물 주인에게 알림을 보낼 수 있어요 · ${Machine.clockText(wait)} 남음",
                fontSize = 13.sp,
                color = Palette.subtle,
                textAlign = TextAlign.Center,
            )

            wait > 0 -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Palette.primarySoft),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SvgIcon(R.drawable.ic_available, 20.dp, Palette.primary)
                    Spacer(Modifier.width(8.dp))
                    Text("주인에게 알림을 보냈어요", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Palette.primary)
                }
                Text("${ceil(wait / 1000.0).toInt()}초 뒤에 다시 보낼 수 있어요", fontSize = 13.sp, color = Palette.subtle)
            }

            else -> {
                PrimaryButton("세탁물 주인에게 알림 보내기", R.drawable.ic_bell) {
                    withNotificationPermission { store.remindOwner(machine.id) }
                }
                Text("프로토타입에서는 주인이 받을 알림이 이 기기에 표시돼요.", fontSize = 12.sp, color = Palette.subtle)
            }
        }
    }
}

/** 큰 버튼 */
@Composable
fun PrimaryButton(title: String, icon: Int, filled: Boolean = true, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (filled) Palette.primary else Palette.primarySoft)
            .clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SvgIcon(icon, 20.dp, if (filled) Color.White else Palette.primary)
        Spacer(Modifier.width(8.dp))
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = if (filled) Color.White else Palette.primary)
    }
}

/** "N명이 이 기기를 지켜보고 있어요" */
@Composable
private fun WatchersLine(store: LaundryStore, machine: Machine) {
    val others = store.watcherCount(machine, includeMe = false)
    val me = store.isNotifying(machine)
    // 카드에는 '1명 보는 중'(나)이 뜨는데 상세 화면에는 아무것도 안 뜨던 문제: 나만 보고 있을 때도 보여 줌
    val text = when {
        others == 0 && !me -> return
        others == 0 -> "지금은 나만 이 기기를 기다리고 있어요"
        me -> "나 말고 ${others}명도 이 기기를 기다리고 있어요"
        else -> "${others}명이 이 기기를 지켜보고 있어요"
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Palette.mutedFill)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SvgIcon(R.drawable.ic_eye, 16.dp, Palette.subtle)
        Spacer(Modifier.width(6.dp))
        Text(text, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Palette.ink)
    }
}

/** 문 자석 센서 + 무게 센서 상태 (시연용) */
@Composable
private fun SensorPanel(store: LaundryStore, machine: Machine, state: DisplayState) {
    val liveSensor = store.sensorFor(machine)
    if (liveSensor != null && liveSensor.isConnected) {
        LiveSensorPanel(liveSensor)
        return
    }
    val doorOpen = store.isDoorOpen(machine)
    val kg = store.loadKg(machine)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Palette.background)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("센서 (시연용)", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Palette.ink)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SensorTile(
                R.drawable.ic_magnet, "문 자석 센서",
                if (doorOpen) "열림" else "닫힘",
                active = doorOpen, modifier = Modifier.weight(1f),
            )
            SensorTile(
                R.drawable.ic_weight, "무게 센서",
                if (kg > 0f) String.format(java.util.Locale.US, "%.1fkg", kg) else "비어 있음",
                active = kg > 0f, modifier = Modifier.weight(1f),
            )
        }
        when (state) {
            DisplayState.PICKUP -> {
                PrimaryButton(
                    if (doorOpen) "문 열림 감지 중…" else "문 열기 (빨래 꺼내는 상황)",
                    R.drawable.ic_magnet,
                    filled = false,
                ) { store.simulateDoorOpen(machine.id) }
                SensorCaption("문이 열리고 무게가 0kg이 되면 '빨래 꺼냄'으로 자동 처리돼요. 버튼을 누르지 않아도 다음 사람이 바로 알 수 있어요.")
            }
            DisplayState.RUNNING, DisplayState.SOON ->
                SensorCaption("작동 중에는 문이 잠겨 있어요. 세탁이 끝난 뒤 문이 열리는 순간을 수거 시점으로 기록해요.")
            DisplayState.AVAILABLE ->
                SensorCaption("빈 기기예요. 문이 열리고 무게가 늘어나면 사용 시작으로 볼 수 있어요.")
            DisplayState.BROKEN ->
                SensorCaption("고장 상태에서는 센서 신호를 무시해요.")
        }
    }
}

@Composable
private fun SensorTile(icon: Int, title: String, value: String, active: Boolean, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SvgIcon(icon, 22.dp, if (active) Palette.primary else Palette.subtle)
        Spacer(Modifier.width(8.dp))
        Column {
            Text(title, fontSize = 11.sp, color = Palette.subtle)
            Text(
                value,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = if (active) Palette.primary else Palette.ink,
            )
        }
    }
}

@Composable
private fun SensorCaption(text: String) {
    Text(text, fontSize = 12.sp, color = Palette.subtle)
}

/** 세탁기에 붙일 QR 코드 보기 */
@Composable
private fun QrButton(store: LaundryStore, machine: Machine) {
    val content = store.qrContent(machine) ?: return
    val uriHandler = LocalUriHandler.current
    var show by remember { mutableStateOf(false) }
    PrimaryButton("이 기기의 QR 코드 보기", R.drawable.ic_qr, filled = false) { show = true }
    if (show) {
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text("${store.roomName(machine.id)} ${machine.name}", fontSize = 18.sp) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    QrCode(content, Modifier.size(220.dp))
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "세탁기에 붙여 두면 앱이 없는 사람도 휴대폰 카메라로 찍어서 웹에서 이 기기 상태와 남은 시간을 볼 수 있어요. " +
                            "앱의 'QR 스캔'으로 찍으면 앱에서 바로 이 화면이 열려요.",
                        fontSize = 13.sp,
                        color = Palette.subtle,
                        textAlign = TextAlign.Center,
                    )
                    if (!store.webShareOn) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "웹 현황은 세탁실 중계 휴대폰에서 '진동 센서 → 웹 현황 중계'를 켜야 보여요.",
                            fontSize = 12.sp,
                            color = Palette.subtle,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            },
            dismissButton = { TextButton(onClick = { uriHandler.openUri(content) }) { Text("웹으로 보기") } },
            confirmButton = { TextButton(onClick = { show = false }) { Text("닫기") } },
            containerColor = Color.White,
        )
    }
}

/** 실제 ESP32 센서가 연결된 기기 */
@Composable
private fun LiveSensorPanel(hub: SensorHub.SensorUnit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(hub.phase.color.copy(alpha = 0.08f))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("실시간 센서 ${hub.name} 연결됨 · 지금 ${hub.phase.label}", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = hub.phase.color)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SensorTile(
                R.drawable.ic_magnet, "문 자석 센서",
                if (hub.doorOpen) "열림" else "닫힘",
                active = hub.doorOpen, modifier = Modifier.weight(1f),
            )
            SensorTile(
                R.drawable.ic_chart, "진동 (ADXL335)",
                String.format(java.util.Locale.US, "%.3fg", hub.features.rmsG),
                active = hub.features.motion != Motion.STILL, modifier = Modifier.weight(1f),
            )
        }
        SensorCaption("지금 진동: ${hub.features.motion.label}. 자세한 그래프와 기록은 홈 → 진동 센서에서 볼 수 있어요.")
    }
}
