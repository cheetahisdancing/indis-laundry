package com.indis.laundry

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val quietColor = Color(0xFFE6EEFF)
private val middleColor = Color(0xFFF7C98B)
private val busyColor = Color(0xFFC2410C)

/** 혼잡도(0~1) → 색 (한산: 연한 파랑 → 보통: 살구 → 붐빔: 주황) */
fun busyColor(v: Float): Color =
    if (v < 0.5f) lerp(quietColor, middleColor, v / 0.5f) else lerp(middleColor, busyColor, (v - 0.5f) / 0.5f)

/** 다음 주 혼잡 예측: 요일 × 시간대 히트맵 */
@Composable
fun ForecastScreen(store: LaundryStore, onBack: () -> Unit) {
    val roomId = store.selectedRoomId
    val forecast = remember(roomId) { store.forecast(roomId) }
    val busiest = forecast.busiest()
    val quietest = forecast.quietest()
    var selected by rememberSaveable(roomId) { mutableStateOf(busiest) }

    Scaffold(
        containerColor = Palette.background,
        topBar = { SubScreenTopBar("다음 주 혼잡 예측", onBack) },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            RoomPicker(store)

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                InsightTile(
                    title = "가장 붐빌 때",
                    value = "${forecast.dayLabel(busiest.first)} ${forecast.slotLabel(busiest.second)}",
                    detail = "예상 대기 약 ${forecast.waitMinutes(busiest.first, busiest.second)}분",
                    color = busyColor,
                    modifier = Modifier.weight(1f),
                )
                InsightTile(
                    title = "추천 시간",
                    value = "${forecast.dayLabel(quietest.first)} ${forecast.slotLabel(quietest.second)}",
                    detail = "바로 쓸 가능성이 높아요",
                    color = Palette.primary,
                    modifier = Modifier.weight(1f),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Palette.card)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    "${store.currentRoom.name} · ${forecast.rangeLabel}",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = Palette.ink,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                Heatmap(forecast, selected) { selected = it }
            }

            SelectedInfo(forecast, selected)
            Legend()

            Text(
                "실제 서비스에서는 지난 몇 주의 세탁기 사용 기록으로 예측해요. 지금은 인터뷰에서 들은 패턴" +
                    "(밤 9시 이후·일요일 밤 붐빔, 오전 한산, 주말 낮 증가)으로 만든 예시 데이터예요.",
                fontSize = 12.sp,
                color = Palette.subtle,
            )
        }
    }
}

@Composable
private fun Heatmap(forecast: WeekForecast, selected: Pair<Int, Int>, onSelect: (Pair<Int, Int>) -> Unit) {
    val labelWidth = 44.dp
    // 요일 머리글
    Row {
        Spacer(Modifier.width(labelWidth))
        forecast.dates.indices.forEach { d ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    forecast.dayLabel(d),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (d >= 5) Palette.danger else Palette.ink,
                )
                Text(forecast.dateLabel(d), fontSize = 10.sp, color = Palette.subtle)
            }
        }
    }
    forecast.slotStarts.indices.forEach { s ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${forecast.slotStarts[s]}시",
                fontSize = 11.sp,
                color = Palette.subtle,
                modifier = Modifier.width(labelWidth),
            )
            forecast.dates.indices.forEach { d ->
                val v = forecast.busy[d][s]
                val isSel = selected == (d to s)
                Box(
                    Modifier
                        .weight(1f)
                        .height(30.dp)
                        .padding(2.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(busyColor(v))
                        .then(if (isSel) Modifier.border(2.dp, Palette.ink, RoundedCornerShape(6.dp)) else Modifier)
                        .clickable { onSelect(d to s) }
                        .semantics {
                            contentDescription =
                                "${forecast.dayLabel(d)} ${forecast.slotLabel(s)}, ${forecast.levelLabel(v)}"
                        },
                )
            }
        }
    }
}

@Composable
private fun SelectedInfo(forecast: WeekForecast, cell: Pair<Int, Int>) {
    val (d, s) = cell
    val v = forecast.busy[d][s]
    val wait = forecast.waitMinutes(d, s)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.card)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(18.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(busyColor(v)),
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                "${forecast.dayLabel(d)}요일 (${forecast.dateLabel(d)}) ${forecast.slotLabel(s)}",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = Palette.ink,
            )
            Text(
                "${forecast.levelLabel(v)} · " + if (wait == 0) "대기 없이 쓸 수 있을 것 같아요" else "예상 대기 약 ${wait}분",
                fontSize = 13.sp,
                color = Palette.subtle,
            )
        }
        Text("${(v * 100).toInt()}%", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Palette.ink)
    }
}

@Composable
private fun InsightTile(title: String, value: String, detail: String, color: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.card)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(title, fontSize = 12.sp, color = Palette.subtle)
        Text(value, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = color)
        Text(detail, fontSize = 12.sp, color = Palette.subtle)
    }
}

@Composable
private fun Legend() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("한산", fontSize = 12.sp, color = Palette.subtle)
        Spacer(Modifier.width(6.dp))
        listOf(0f, 0.25f, 0.5f, 0.75f, 1f).forEach {
            Box(
                Modifier
                    .padding(horizontal = 2.dp)
                    .size(width = 26.dp, height = 12.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(busyColor(it)),
            )
        }
        Spacer(Modifier.width(6.dp))
        Text("붐빔", fontSize = 12.sp, color = Palette.subtle, textAlign = TextAlign.Start)
    }
}
