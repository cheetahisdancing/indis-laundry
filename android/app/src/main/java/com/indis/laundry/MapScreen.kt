package com.indis.laundry

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 세탁실 지도: 층별 평면도 위에 기기 위치와 상태를 보여줌 */
@Composable
fun MapScreen(store: LaundryStore, onOpenMachine: (String) -> Unit, onBack: () -> Unit) {
    val recommended = store.recommendedWasher()
    var floor by rememberSaveable { mutableIntStateOf(recommended?.floor ?: 1) }
    // 건물을 바꿨는데 그 층이 없으면 1층으로
    LaunchedEffect(store.selectedRoomId) {
        if (floor !in store.floors) floor = store.floors.firstOrNull() ?: 1
    }

    Scaffold(
        containerColor = Palette.background,
        topBar = { SubScreenTopBar("세탁실 지도", onBack) },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            RoomPicker(store)

            if (recommended != null) {
                RecommendBanner(store, recommended) { floor = recommended.floor }
            }

            FloorTabs(store.floors, floor) { floor = it }

            FloorPlan(store, floor, recommendedId = recommended?.id, onOpenMachine = onOpenMachine)

            MapLegend()
            Text(
                "지도에서 기기를 누르면 상세 화면이 열려요. 층마다 세탁실 배치는 같아요.",
                fontSize = 12.sp,
                color = Palette.subtle,
            )
        }
    }
}

@Composable
private fun RecommendBanner(store: LaundryStore, machine: Machine, onShow: () -> Unit) {
    val state = machine.displayState(store.now)
    val detail = if (state == DisplayState.AVAILABLE) "지금 바로 쓸 수 있어요"
    else "${Machine.minutesText(machine.remainingMillis(store.now) ?: 0)} 뒤에 비어요"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.primarySoft)
            .clickable(onClick = onShow)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SvgIcon(R.drawable.ic_map, 22.dp, Palette.primary)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("가장 빨리 쓸 수 있는 세탁기", fontSize = 12.sp, color = Palette.primaryDeep)
            Text(
                "${machine.name} · $detail",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = Palette.primary,
            )
        }
        Text("위치 보기", fontSize = 12.sp, color = Palette.primary)
    }
}

@Composable
private fun FloorTabs(floors: List<Int>, selected: Int, onSelect: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        floors.forEach { f ->
            val on = f == selected
            Text(
                "${f}층",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = if (on) Color.White else Palette.ink,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (on) Palette.ink else Palette.card)
                    .border(1.dp, if (on) Palette.ink else Palette.border, RoundedCornerShape(10.dp))
                    .clickable { onSelect(f) }
                    .padding(vertical = 10.dp),
            )
        }
    }
}

/** 한 층의 평면도 (위쪽 벽: 세탁기1·세탁기2·건조기 / 가운데: 정리대·선반 / 아래: 입구) */
@Composable
private fun FloorPlan(store: LaundryStore, floor: Int, recommendedId: String?, onOpenMachine: (String) -> Unit) {
    val machines = store.machinesOnFloor(floor)
    val washers = machines.filter { it.kind == MachineKind.WASHER }
    val dryers = machines.filter { it.kind == MachineKind.DRYER }
    val wallColor = Palette.ink

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.95f)
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White),
    ) {
        val w = maxWidth
        val h = maxHeight

        // 벽 (아래쪽 가운데는 입구라 비워 둠)
        Canvas(Modifier.fillMaxSize()) {
            val t = 4.dp.toPx()
            val half = t / 2
            val doorL = size.width * 0.38f
            val doorR = size.width * 0.62f
            fun wall(a: Offset, b: Offset) = drawLine(wallColor, a, b, strokeWidth = t, cap = StrokeCap.Square)
            wall(Offset(half, half), Offset(size.width - half, half))
            wall(Offset(half, half), Offset(half, size.height - half))
            wall(Offset(size.width - half, half), Offset(size.width - half, size.height - half))
            wall(Offset(half, size.height - half), Offset(doorL, size.height - half))
            wall(Offset(doorR, size.height - half), Offset(size.width - half, size.height - half))
            // 문이 열리는 호
            drawArc(
                color = Palette.border,
                startAngle = 180f,
                sweepAngle = 90f,
                useCenter = false,
                topLeft = Offset(doorL, size.height - (doorR - doorL)),
                size = androidx.compose.ui.geometry.Size((doorR - doorL) * 2, (doorR - doorL) * 2),
                style = androidx.compose.ui.graphics.drawscope.Stroke(
                    width = 1.5.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)),
                ),
            )
        }

        // 위쪽 벽을 따라 기기 배치
        val slots = washers + dryers
        slots.forEachIndexed { i, m ->
            MapMachine(
                machine = m,
                now = store.now,
                recommended = m.id == recommendedId,
                watchers = store.watcherCount(m),
                onClick = { onOpenMachine(m.id) },
                modifier = Modifier
                    .offset(x = w * (0.05f + i * 0.31f), y = h * 0.05f)
                    .size(w * 0.28f, h * 0.33f),
            )
        }

        Fixture("빨래 정리대", w, h, 0.05f, 0.50f, 0.42f, 0.16f)
        Fixture("세제·바구니 선반", w, h, 0.66f, 0.48f, 0.29f, 0.30f)

        // 입구
        Column(
            modifier = Modifier
                .offset(x = w * 0.38f, y = h * 0.80f)
                .size(w * 0.24f, h * 0.17f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Bottom,
        ) {
            Box(
                Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(Palette.primary),
            )
            Text("입구 (현재 위치)", fontSize = 11.sp, color = Palette.primary, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun Fixture(label: String, w: Dp, h: Dp, x: Float, y: Float, fw: Float, fh: Float) {
    Box(
        modifier = Modifier
            .offset(x = w * x, y = h * y)
            .size(w * fw, h * fh)
            .clip(RoundedCornerShape(8.dp))
            .background(Palette.mutedFill),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 11.sp, color = Palette.subtle, textAlign = TextAlign.Center, modifier = Modifier.padding(4.dp))
    }
}

@Composable
private fun MapMachine(
    machine: Machine,
    now: Long,
    recommended: Boolean,
    watchers: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = machine.displayState(now)
    val shape = RoundedCornerShape(12.dp)
    val short = when (state) {
        DisplayState.RUNNING, DisplayState.SOON -> "${Machine.minutesText(machine.remainingMillis(now) ?: 0)} 남음"
        else -> state.label
    }
    Box(modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clip(shape)
                .background(state.color.copy(alpha = 0.08f))
                .border(if (recommended) 3.dp else 1.5.dp, state.color, shape)
                .clickable(onClick = onClick)
                .semantics(mergeDescendants = true) {
                    contentDescription = "${machine.name}, ${machine.statusText(now)}" +
                        (if (recommended) ", 추천" else "")
                }
                .padding(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            MachineIcon(machine.kind, state, 34.dp)
            Spacer(Modifier.size(8.dp))
            Text(
                "${machine.kind.label}${machine.number}",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = Palette.ink,
                maxLines = 1,
            )
            Text(short, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = state.color, maxLines = 1)
            if (watchers > 0) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SvgIcon(R.drawable.ic_eye, 11.dp, Palette.subtle)
                    Text(" $watchers", fontSize = 10.sp, color = Palette.subtle)
                }
            }
        }
        if (recommended) {
            Text(
                "추천",
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 4.dp, y = (-6).dp)
                    .clip(RoundedCornerShape(50))
                    .background(Palette.primary)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun MapLegend() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        DisplayState.entries.forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(s.color),
                )
                Text(" ${s.label}", fontSize = 11.sp, color = Palette.subtle)
            }
        }
    }
}
