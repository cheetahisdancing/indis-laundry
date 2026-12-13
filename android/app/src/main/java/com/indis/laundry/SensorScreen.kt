package com.indis.laundry

import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 진동 센서 화면: ESP32 연결 · 실시간 모드 분석 · 기록 저장 */
@Composable
fun SensorScreen(store: LaundryStore, actions: AppActions, onBack: () -> Unit) {
    val hub = store.sensor
    val unit = hub.selected
    Scaffold(
        containerColor = Palette.background,
        topBar = { SubScreenTopBar("진동 센서", onBack) },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ConnectionCard(store, hub, actions)
            WebShareCard(store)
            if (unit != null) {
                PhaseCard(hub, unit)
                GraphCard(hub, unit)
                LinkCard(store, unit)
            }
            RecordCard(hub, unit)
            SettingsCard(hub, unit)
            EventsCard(hub)
        }
    }
}

// ---------- 공통 카드 ----------

@Composable
private fun Card(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Palette.card)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(title, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Palette.ink)
        content()
    }
}

@Composable
private fun Caption(text: String) = Text(text, fontSize = 12.sp, color = Palette.subtle)

private fun fmt(pattern: String, vararg args: Any) = String.format(Locale.US, pattern, *args)

// ---------- 연결 ----------

@Composable
private fun ConnectionCard(store: LaundryStore, hub: SensorHub, actions: AppActions) {
    val connected = hub.connectedSensors.size
    val dotColor = when {
        connected > 0 -> Color(0xFF15803D)
        hub.scanning -> Color(0xFFA16207)
        else -> Palette.subtle
    }
    Card("ESP32 센서 연결 (여러 대 가능)") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                when {
                    hub.scanning -> "센서 찾는 중… (${connected}대 연결됨)"
                    connected > 0 -> "${connected}대 연결됨"
                    else -> LinkStatus.OFF.label
                },
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = Palette.ink,
            )
        }
        hub.sensors.forEach { u ->
            SensorRow(store, hub, u, selected = u.id == hub.selected?.id)
        }
        if (hub.scanning) {
            PrimaryButton("찾기 멈추기", R.drawable.ic_broken, filled = false) { hub.stopScan() }
        } else {
            PrimaryButton(
                if (hub.sensors.isEmpty()) "센서 찾기" else "센서 더 찾기 · 다시 연결",
                R.drawable.ic_magnet,
            ) { actions.withBluetooth { hub.connect() } }
        }
        if (connected > 0) {
            TextButton(onClick = { hub.disconnectAll() }) {
                Text("모든 센서 연결 끊기", fontSize = 13.sp, color = Palette.danger)
            }
        }
        Caption(
            "ESP32에 indis_sensor 코드를 올리고 전원을 켠 뒤 눌러 주세요. 10초 동안 'INDIS'로 시작하는 센서를 " +
                "모두 찾아 동시에 연결해요. 센서를 눌러 고르면 아래에서 그 센서의 상태를 보고 세탁기를 연결할 수 있어요.",
        )
    }
}

/** 센서 목록의 한 줄 (누르면 아래 카드들이 이 센서를 보여줌) */
@Composable
private fun SensorRow(store: LaundryStore, hub: SensorHub, unit: SensorHub.SensorUnit, selected: Boolean) {
    val dot = when (unit.status) {
        LinkStatus.CONNECTED -> Color(0xFF15803D)
        LinkStatus.OFF -> Palette.subtle
        else -> Color(0xFFA16207)
    }
    val linked = store.linkedMachineId(unit.id)?.let { store.machine(it) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .border(if (selected) 2.dp else 1.dp, if (selected) Palette.primary else Palette.border, RoundedCornerShape(10.dp))
            .clickable { hub.select(unit.id) }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dot),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(unit.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Palette.ink, maxLines = 1)
            Text(
                buildString {
                    append(unit.status.label)
                    if (unit.isConnected) append(" · ${unit.phase.label}")
                    append(" · ")
                    append(if (linked != null) "${store.roomName(linked.id)} ${linked.name}" else "세탁기 연결 안 함")
                },
                fontSize = 12.sp,
                color = Palette.subtle,
                maxLines = 1,
            )
        }
        if (unit.isConnected) {
            TextButton(onClick = { hub.disconnect(unit) }) { Text("끊기", fontSize = 12.sp, color = Palette.danger) }
        }
    }
}

// ---------- 지금 모드 ----------

@Composable
private fun PhaseCard(hub: SensorHub, unit: SensorHub.SensorUnit) {
    val phase = unit.phase
    val f = unit.features
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(phase.color.copy(alpha = 0.10f))
            .border(2.dp, phase.color, RoundedCornerShape(14.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("지금 세탁기 상태 · ${unit.name}", fontSize = 12.sp, color = Palette.subtle)
        val eta = unit.finishEta
        val leftMin = ((eta - System.currentTimeMillis()).coerceAtLeast(0L) + 59_999L) / 60_000L
        Text(
            when (phase) {
                WashPhase.FINAL_SPIN -> if (leftMin > 0) "약 ${leftMin}분 남음" else "곧 끝나요"
                else -> phase.label
            },
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            color = phase.color,
        )
        if (phase == WashPhase.IDLE || phase == WashPhase.DONE) {
            val sec = unit.startProgressMillis / 1000
            if (sec > 0) {
                Caption("진동 감지 ${sec}초째 · ${hub.settings.startSec}초 이어지면 '세탁 중'으로 바뀌어요")
            }
        }
        if (phase == WashPhase.FINAL_SPIN) {
            Text(
                "마지막 탈수 중 · 끝나면 알림을 보내 드려요",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = WashPhase.FINAL_SPIN.color,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.White)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
        Text(
            "지금 진동: ${f.motion.label}",
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = Palette.ink,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip(fmt("진동 %.3fg", f.rmsG))
            Chip(if (f.domHz > 0f) fmt("주파수 %.1fHz", f.domHz) else "주파수 -")
            Chip(if (unit.doorOpen) "문 열림" else "문 닫힘", highlight = unit.doorOpen)
        }
        if (phase.isActive && unit.stillMillis > 0) {
            val limit = if (phase == WashPhase.FINAL_SPIN) hub.settings.stillToDoneSec else hub.settings.stillToDoneNoFinalSec
            Caption("진동 멈춤 ${unit.stillMillis / 1000}초 · ${limit}초 넘게 멈추면 '세탁 끝'으로 판단하고 알림을 보내요")
        }
        if (!unit.isConnected) Caption("이 센서는 지금 연결되어 있지 않아요. 연결하면 실시간으로 바뀌어요.")
        TextButton(onClick = { unit.resetAnalysis() }) { Text("분석 처음부터 다시", fontSize = 13.sp) }
    }
}

@Composable
private fun Chip(text: String, highlight: Boolean = false) {
    Text(
        text,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        color = if (highlight) Color.White else Palette.ink,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (highlight) Palette.primary else Color.White)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

// ---------- 실시간 그래프 ----------

@Composable
private fun GraphCard(hub: SensorHub, unit: SensorHub.SensorUnit) {
    val data = unit.graph
    val s = hub.settings
    Card("실시간 진동 (최근 10초)") {
        val maxG = maxOf(s.tumbleRmsG * 6f, data.maxOrNull() ?: 0f, 0.2f)
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(140.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Palette.background),
        ) {
            val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 8f))
            fun yOf(g: Float) = size.height - (g / maxG).coerceIn(0f, 1f) * size.height
            // 기준선: 회전(파랑), 탈수(주황). 흔들림 크기는 RMS보다 크게 나오니 RMS×1.4 근처가 평균
            drawLine(WashPhase.RUNNING.color, Offset(0f, yOf(s.tumbleRmsG)), Offset(size.width, yOf(s.tumbleRmsG)), 2f, pathEffect = dash)
            if (data.size > 1) {
                val path = Path()
                val dx = size.width / 249f
                val start = 250 - data.size
                data.forEachIndexed { i, g ->
                    val x = (start + i) * dx
                    if (i == 0) path.moveTo(x, yOf(g)) else path.lineTo(x, yOf(g))
                }
                drawPath(path, Palette.ink, style = Stroke(width = 2.5f, join = StrokeJoin.Round))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LegendDot(WashPhase.RUNNING.color, fmt("진동 기준 %.3fg (이 위면 진동 있음)", s.tumbleRmsG))
        }
    }
}

@Composable
private fun LegendDot(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(width = 14.dp, height = 3.dp)
                .background(color),
        )
        Text(" $text", fontSize = 11.sp, color = Palette.subtle)
    }
}

// ---------- 앱 기기와 연결 ----------

@Composable
private fun LinkCard(store: LaundryStore, unit: SensorHub.SensorUnit) {
    var expanded by remember { mutableStateOf(false) }
    val linked = store.linkedMachineId(unit.id)?.let { store.machine(it) }
    Card("${unit.name} 센서 ↔ 앱의 세탁기") {
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .border(1.dp, Palette.border, RoundedCornerShape(10.dp))
                    .clickable { expanded = true }
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SvgIcon(R.drawable.ic_washer, 20.dp, if (linked != null) Palette.primary else Palette.subtle)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (linked != null) "${store.roomName(linked.id)} ${linked.name}" else "연결 안 함",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = Palette.ink,
                    modifier = Modifier.weight(1f),
                )
                Text("변경", fontSize = 13.sp, color = Palette.subtle)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text("연결 안 함") }, onClick = { store.linkSensor(unit.id, null); expanded = false })
                store.floors.forEach { floor ->
                    store.machinesOnFloor(floor).forEach { m ->
                        val other = store.sensorFor(m)?.takeIf { it.id != unit.id }
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "${store.currentRoom.name} ${m.name}" +
                                        (other?.let { " (지금 ${it.name})" } ?: ""),
                                )
                            },
                            onClick = { store.linkSensor(unit.id, m.id); expanded = false },
                        )
                    }
                }
            }
        }
        Caption(
            "연결하면 이 기기 카드가 센서대로 바뀌어요: 진동 30초 이상 → 사용 중, 마지막 탈수 → 5분 남음, " +
                "진동 멈춤 → 수거 대기 + 알림, 문 열림 → 사용 가능. 센서마다 다른 세탁기를 고르면 여러 대가 동시에 작동해요.",
        )
    }
}

// ---------- 기록 ----------

@Composable
private fun RecordCard(hub: SensorHub, unit: SensorHub.SensorUnit?) {
    val context = LocalContext.current
    val file = unit?.recordingFile
    Card("기록 저장 (CSV)") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("연결되면 자동으로 계속 기록", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Palette.ink)
                Caption("센서가 연결되어 있는 동안 모든 진동을 센서별 파일로 저장해요. 1시간마다 새 파일로 나눠요.")
            }
            Switch(
                checked = hub.autoRecord,
                onCheckedChange = { hub.changeAutoRecord(it) },
                colors = SwitchDefaults.colors(checkedTrackColor = Palette.primary),
            )
        }
        if (unit != null && file == null) {
            PrimaryButton("${unit.name} 기록 시작", R.drawable.ic_timer, filled = unit.isConnected) {
                if (unit.isConnected) unit.startRecording()
            }
            Caption("100Hz 원본 값(X·Y·Z mV)과 문 상태, 분석 결과, 아래에서 고른 정답 라벨이 한 줄씩 저장돼요.")
        } else if (unit != null) {
            val sec = (System.currentTimeMillis() - unit.recordingStartedAt) / 1000
            Text(
                "${unit.name} 기록 중 · ${sec / 60}분 ${sec % 60}초 · ${unit.recordedRows}줄",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = Palette.danger,
            )
            PrimaryButton("기록 중지하고 저장", R.drawable.ic_available) { unit.stopRecording() }
        }

        if (unit != null) {
            Text("지금 실제 상태 (정답 라벨 · ${unit.name})", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Palette.ink)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val options = listOf<TruthLabel?>(null) + TruthLabel.entries
                options.forEach { opt ->
                    val on = unit.label == opt
                    Text(
                        opt?.label ?: "없음",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (on) Color.White else Palette.ink,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (on) (opt?.color ?: Palette.ink) else Palette.mutedFill)
                            .clickable { unit.label = opt }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
            Caption("세탁기 앞에서 실제 단계가 바뀔 때마다 눌러 두면, 나중에 분석 기준을 맞추거나 학습 데이터로 쓸 수 있어요.")
        }

        if (hub.recordings.isNotEmpty()) {
            Text("저장된 기록", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Palette.ink)
            hub.recordings.take(10).forEach { f ->
                RecordingRow(
                    f,
                    onShare = { share(context, f) },
                    onDelete = { hub.deleteRecording(f) },
                )
            }
        }
    }
}

@Composable
private fun RecordingRow(file: File, onShare: () -> Unit, onDelete: () -> Unit) {
    val date = SimpleDateFormat("M/d HH:mm", Locale.KOREA).format(Date(file.lastModified()))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(file.name, fontSize = 13.sp, color = Palette.ink, maxLines = 1)
            Text(fmt("%s · %.1f MB", date, file.length() / 1_048_576.0), fontSize = 11.sp, color = Palette.subtle)
        }
        TextButton(onClick = onShare) { Text("공유", fontSize = 13.sp) }
        TextButton(onClick = onDelete) { Text("삭제", fontSize = 13.sp, color = Palette.danger) }
    }
}

/** 메일·카톡·드라이브 등으로 CSV 보내기 */
private fun share(context: android.content.Context, file: File) {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/csv")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, file.name)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, "기록 보내기"))
}

// ---------- 판단 기준 ----------

@Composable
private fun SettingsCard(hub: SensorHub, unit: SensorHub.SensorUnit?) {
    val s = hub.settings
    Card("판단 기준 (민감도)") {
        SettingSlider(
            fmt("진동으로 볼 세기: %.3fg", s.tumbleRmsG),
            s.tumbleRmsG, 0.01f..0.30f,
        ) { hub.updateSettings(s.copy(tumbleRmsG = it)) }
        SettingSlider(
            "진동이 이만큼 이어지면 '세탁 중': ${s.startSec}초",
            s.startSec.toFloat(), 5f..120f,
        ) { hub.updateSettings(s.copy(startSec = it.toInt())) }
        SettingSlider(
            "마지막 탈수 후 이만큼 멈추면 '세탁 끝': ${s.stillToDoneSec}초",
            s.stillToDoneSec.toFloat(), 5f..300f,
        ) { hub.updateSettings(s.copy(stillToDoneSec = it.toInt())) }
        SettingSlider(
            "마지막 탈수를 못 찾았을 때 '세탁 끝'까지: ${s.stillToDoneNoFinalSec}초",
            s.stillToDoneNoFinalSec.toFloat(), 10f..900f,
        ) { hub.updateSettings(s.copy(stillToDoneNoFinalSec = it.toInt())) }
        if (unit != null && unit.isConnected) {
            PrimaryButton("${unit.name} 지금 상태로 보정 (세탁기가 멈춰 있을 때)", R.drawable.ic_weight, filled = false) {
                hub.calibrateStill(unit)
            }
        }
        Caption(
            "마지막 탈수는 강한 진동(10~18Hz)이 ${s.finalSpinSec}초 넘게 이어질 때 감지하고 ${s.finalSpinMinutesLeft}분 남았다고 알려요. " +
                "손으로 시연할 때: 시작 시간을 10초, 끝 시간을 10초로 줄이고 → 10초 넘게 흔들기 = 세탁 중, " +
                "가만히 두기 = 세탁 끝 + 알림, 문 센서 자석 떼기 = 빨래 수거.",
        )
    }
}

@Composable
private fun SettingSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Column {
        Text(label, fontSize = 13.sp, color = Palette.ink)
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            colors = SliderDefaults.colors(thumbColor = Palette.primary, activeTrackColor = Palette.primary),
        )
    }
}

// ---------- 이벤트 ----------

@Composable
private fun EventsCard(hub: SensorHub) {
    if (hub.events.isEmpty()) return
    val fmtTime = remember { SimpleDateFormat("HH:mm:ss", Locale.KOREA) }
    Card("감지 기록") {
        hub.events.take(12).forEach { e ->
            Row {
                Text(fmtTime.format(Date(e.time)), fontSize = 12.sp, color = Palette.subtle, modifier = Modifier.width(64.dp))
                Text(e.text, fontSize = 13.sp, color = Palette.ink)
            }
        }
    }
}

// ---------- 웹 현황 중계 ----------

/**
 * 이 휴대폰이 보고 있는 현황(센서 포함)을 웹에 올림.
 * 세탁기 QR을 찍은 사람은 앱이 없어도 웹 페이지에서 이 현황을 봐요.
 */
@Composable
private fun WebShareCard(store: LaundryStore) {
    val uriHandler = LocalUriHandler.current
    var url by remember { mutableStateOf(store.webDbUrl) }
    Card("웹 현황 중계 (QR로 앱 없이 보기)") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("이 휴대폰을 중계기로 쓰기", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Palette.ink)
                Caption(
                    when {
                        !store.webShareOn -> "꺼짐"
                        store.webLastError != null -> "전송 실패: ${store.webLastError}"
                        store.webLastSentAt != null ->
                            "켜짐 · 마지막 전송 ${((store.now - store.webLastSentAt!!) / 1000).coerceAtLeast(0)}초 전"
                        else -> "켜짐 · 첫 전송 준비 중"
                    },
                )
            }
            Switch(
                checked = store.webShareOn,
                onCheckedChange = { store.setWebShare(it, url) },
                colors = SwitchDefaults.colors(checkedTrackColor = Palette.primary),
            )
        }
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("Firebase Realtime Database 주소") },
            placeholder = { Text("https://...firebasedatabase.app") },
            singleLine = true,
            enabled = !store.webShareOn,
            modifier = Modifier.fillMaxWidth(),
        )
        Caption(
            "세탁실에서 센서와 연결해 둔 휴대폰 한 대만 켜 두세요. 앱을 켜 둔 동안 현황(남은 시간, 센서 상태)을 " +
                "5초~1분마다 올리고, QR을 찍은 사람은 웹에서 그 현황을 봐요.",
        )
        TextButton(onClick = { uriHandler.openUri(WebStatus.WEB_BASE_URL + "?r=" + store.selectedRoomId) }) {
            Text("웹 현황 페이지 열어 보기")
        }
    }
}
