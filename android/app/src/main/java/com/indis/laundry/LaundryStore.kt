package com.indis.laundry

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/**
 * 앱 전체 상태. 지금은 예시 데이터로 동작하고,
 * 나중에 실제 서버/센서와 연결할 때 이 클래스만 바꾸면 됩니다. (iOS LaundryStore.swift와 동일)
 */
class LaundryStore(app: Application) : AndroidViewModel(app) {

    private val notifier = Notifier(app)
    private val prefs = app.getSharedPreferences("indis", Context.MODE_PRIVATE)

    // ---------- 상태 ----------

    var now by mutableLongStateOf(System.currentTimeMillis())
        private set

    val rooms: List<LaundryRoom> = buildList {
        for (n in 1..10) add(LaundryRoom("dorm$n", "생활관 ${n}동", "생활관"))
        for (n in 1..3) add(LaundryRoom("female$n", "여사 ${n}동", "여사"))
    }

    var selectedRoomId by mutableStateOf(rooms[0].id)

    var machinesByRoom by mutableStateOf(createSampleData())
        private set

    /** 즐겨찾는 기기 (건물·층·종류·번호로 만든 고정 키, 앱을 껐다 켜도 유지) */
    var favoriteKeys by mutableStateOf(prefs.getStringSet(FAVORITES_KEY, emptySet())!!.toSet())
        private set

    /** '빈 세탁기 생기면 알림' 켜짐 여부 */
    var notifyWhenFree by mutableStateOf(false)
        private set

    /** 끝나면 알림 받기로 한 기기들 */
    var notifyMachineIds by mutableStateOf(emptySet<String>())
        private set

    /** 다른 사람 빨래가 수거 대기로 이만큼 지나면 꺼내 간 것으로 시뮬레이션 */
    private val simulatedPickupDelay = 8 * 60_000L

    init {
        viewModelScope.launch {
            while (isActive) {
                delay(1000)
                tick()
                publishWebIfNeeded()
            }
        }
    }

    // ---------- 읽기용 값 ----------

    val currentRoom: LaundryRoom get() = rooms.firstOrNull { it.id == selectedRoomId } ?: rooms[0]

    val roomGroups = listOf("생활관", "여사")

    fun roomsIn(group: String) = rooms.filter { it.group == group }

    val machines: List<Machine> get() = machinesByRoom[selectedRoomId].orEmpty()

    val floors: List<Int> get() = machines.map { it.floor }.distinct().sorted()

    fun machinesOnFloor(floor: Int): List<Machine> =
        machines.filter { it.floor == floor }.sortedWith(compareBy({ it.kind.order }, { it.number }))

    fun machine(id: String): Machine? = machinesByRoom.values.firstNotNullOfOrNull { list -> list.firstOrNull { it.id == id } }

    fun roomName(machineId: String): String {
        val roomId = roomIdOf(machineId) ?: return "세탁실"
        return rooms.firstOrNull { it.id == roomId }?.name ?: "세탁실"
    }

    fun availableCount(kind: MachineKind): Int =
        machines.count { it.kind == kind && it.displayState(now) == DisplayState.AVAILABLE }

    /** 가장 빨리 비는 기기까지 남은 시간 문구 */
    fun soonestWaitText(kind: MachineKind): String {
        if (availableCount(kind) > 0) return "지금 바로"
        val soonest = machines.filter { it.kind == kind }.mapNotNull { it.remainingMillis(now) }.minOrNull()
            ?: return "정보 없음"
        return Machine.minutesText(soonest)
    }

    fun isNotifying(machine: Machine) = machine.id in notifyMachineIds

    // ---------- 즐겨찾기 ----------

    private fun favoriteKey(machine: Machine): String? {
        val roomId = roomIdOf(machine.id) ?: return null
        return keyOf(roomId, machine)
    }

    private fun keyOf(roomId: String, m: Machine) = "$roomId|${m.floor}|${m.kind.name.lowercase()}|${m.number}"

    fun isFavorite(machine: Machine): Boolean = favoriteKey(machine)?.let { it in favoriteKeys } ?: false

    fun toggleFavorite(machine: Machine) {
        val key = favoriteKey(machine) ?: return
        favoriteKeys = if (key in favoriteKeys) favoriteKeys - key else favoriteKeys + key
        prefs.edit().putStringSet(FAVORITES_KEY, favoriteKeys).apply()
    }

    /** 즐겨찾는 기기 전체 (건물 순서 → 층 → 세탁기/건조기 → 번호) */
    val favoriteMachines: List<FavoriteItem>
        get() = rooms.flatMap { room ->
            machinesByRoom[room.id].orEmpty()
                .filter { keyOf(room.id, it) in favoriteKeys }
                .sortedWith(compareBy({ it.floor }, { it.kind.order }, { it.number }))
                .map { FavoriteItem(room, it) }
        }

    // ---------- 동작 ----------

    fun refresh() {
        now = System.currentTimeMillis()
    }

    fun selectRoom(id: String) {
        selectedRoomId = id
    }

    fun start(id: String, course: WashCourse) {
        val startedAt = System.currentTimeMillis()
        update(id) {
            it.copy(
                status = MachineStatus.Running(startedAt, startedAt + course.millis, course),
                startedByMe = true,
                lastRemindedAt = null,
            )
        }
        now = startedAt
    }

    fun markCollected(id: String) {
        update(id) { it.copy(status = MachineStatus.Available, startedByMe = false, lastRemindedAt = null) }
        machine(id)?.let { machineBecameFree(it) }
    }

    fun reportBroken(id: String) {
        cancelNotify(id)
        update(id) { it.copy(status = MachineStatus.Broken, startedByMe = false) }
    }

    fun markFixed(id: String) {
        update(id) { it.copy(status = MachineStatus.Available) }
        machine(id)?.let { machineBecameFree(it) }
    }

    fun toggleNotify(machine: Machine) {
        if (machine.id in notifyMachineIds) {
            cancelNotify(machine.id)
            return
        }
        val running = machine.status as? MachineStatus.Running ?: return
        notifyMachineIds = notifyMachineIds + machine.id
        val (title, body) = finishedMessage(machine, running.course)
        notifier.schedule(machine.id, title, body, running.endsAt)
    }

    /**
     * 수거 대기 3분이 지난 기기의 주인에게 알림 보내기.
     * 프로토타입에서는 '주인이 받게 될 알림'을 이 기기에 띄워서 보여줍니다.
     */
    fun remindOwner(id: String): Boolean {
        val m = machine(id) ?: return false
        val since = m.pickupSince(now) ?: return false
        if (!m.isPickupOverdue(now) || m.millisUntilRemindable(now) > 0) return false

        val minutes = ((now - since) / 60_000L).toInt()
        update(id) { it.copy(lastRemindedAt = System.currentTimeMillis()) }
        notifier.showNow(
            "빨래를 꺼내 주세요",
            "${roomName(id)} ${m.name} 세탁이 끝난 지 ${minutes}분이 지났어요. 다음 사람이 기다리고 있어요.",
        )
        return true
    }

    fun changeNotifyWhenFree(on: Boolean) {
        notifyWhenFree = on
    }

    // ---------- 같이 지켜보는 사람 수 ----------

    /**
     * 이 기기를 지켜보고 있는 사람 수 (프로토타입은 시뮬레이션).
     * 곧 끝나는 기기일수록 많이 봄. includeMe면 내 알림도 포함.
     * 예전에는 45초마다 난수를 새로 뽑아서 4명 → 0명처럼 갑자기 튀었음.
     * 지금은 기기마다 시작점이 다른 느린 물결이라 45초마다 많아야 한 명씩만 바뀜.
     */
    fun watcherCount(machine: Machine, includeMe: Boolean = true): Int {
        val range = when (machine.displayState(now)) {
            DisplayState.SOON -> 1..4
            DisplayState.RUNNING -> 0..2
            DisplayState.PICKUP -> 1..3
            else -> 0..0
        }
        val others = if (range.last == 0) 0 else {
            val key = favoriteKey(machine) ?: machine.id
            val start = Math.floorMod(key.hashCode(), 1000) / 1000.0 * 2 * Math.PI
            val wave = (Math.sin(start + (now / 45_000L) * 0.6) + 1) / 2 // 0~1, 한 칸에 0.3 이하로 변함
            range.first + Math.round(wave * (range.last - range.first)).toInt()
        }
        return others + if (includeMe && isNotifying(machine)) 1 else 0
    }

    // ---------- 센서 (문 자석 센서 + 무게 센서) ----------

    /** 지금 문이 열려 있는 기기 */
    var doorOpenIds by mutableStateOf(emptySet<String>())
        private set

    /** 무게 센서가 0kg으로 떨어진 기기 (문 열림 시뮬레이션 중) */
    private var emptiedIds by mutableStateOf(emptySet<String>())

    /** 무게 센서 값(kg). 돌아가는 중이거나 수거 대기면 빨래 무게, 아니면 0 */
    fun loadKg(machine: Machine): Float {
        if (machine.id in emptiedIds) return 0f
        return when (machine.status) {
            is MachineStatus.Running, is MachineStatus.Pickup -> {
                val key = favoriteKey(machine) ?: machine.id
                2.5f + Math.floorMod(key.hashCode(), 41) / 10f
            }
            else -> 0f
        }
    }

    fun isDoorOpen(machine: Machine) = machine.id in doorOpenIds

    /**
     * 문 자석 센서 시연: 문이 열림 → 무게가 0kg으로 떨어짐 → '빨래 꺼냄'으로 자동 처리 → 문 닫힘.
     * 실제 서비스에서는 센서가 서버로 보내는 신호로 같은 처리를 하게 됩니다.
     */
    fun simulateDoorOpen(id: String) {
        if (id in doorOpenIds) return
        doorOpenIds = doorOpenIds + id
        viewModelScope.launch {
            delay(1200)
            emptiedIds = emptiedIds + id
            delay(900)
            val m = machine(id)
            if (m != null && m.displayState(now) == DisplayState.PICKUP) {
                markCollected(id)
                showMessage("문 열림 + 무게 0kg 감지 → 빨래를 꺼낸 것으로 자동 처리했어요")
            }
            delay(1500)
            doorOpenIds = doorOpenIds - id
            emptiedIds = emptiedIds - id
        }
    }

    // ---------- QR 코드 ----------

    /**
     * 세탁기에 붙일 QR 내용: 웹 현황 주소 (https://.../?r={건물}&m={층}-{종류}-{번호}).
     * 휴대폰 카메라로 찍으면 앱이 없어도 웹에서 이 기기 현황이 보이고,
     * 앱의 'QR 스캔'으로 찍으면 앱 안에서 이 기기 화면이 열려요.
     */
    fun qrContent(machine: Machine): String? {
        val roomId = roomIdOf(machine.id) ?: return null
        return WebStatus.webUrl(roomId, machine)
    }

    /** 앱 바로 열기 링크: indis://machine/{건물}/{층}/{종류}/{번호} (예전 QR도 계속 동작) */
    fun appLink(machine: Machine): String? {
        val roomId = roomIdOf(machine.id) ?: return null
        return "indis://machine/$roomId/${machine.floor}/${machine.kind.name.lowercase()}/${machine.number}"
    }

    /** 상세 화면을 열어 달라는 요청 (QR 스캔, 링크) */
    var requestedMachineId by mutableStateOf<String?>(null)
        private set

    fun consumeRequest() {
        requestedMachineId = null
    }

    /** QR/링크 내용으로 기기 찾기 → 그 건물로 바꾸고 상세 화면 열기 (웹 주소 QR, 예전 indis:// QR 모두) */
    fun openFromQr(raw: String?) {
        val uri = raw?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val seg = uri?.pathSegments.orEmpty()
        val target: WebStatus.WebTarget? = if (uri == null) null else when {
            uri.scheme == "indis" && uri.host == "machine" && seg.size == 4 -> {
                val kind = MachineKind.entries.firstOrNull { it.name.lowercase() == seg[2] }
                val floor = seg[1].toIntOrNull()
                val number = seg[3].toIntOrNull()
                if (kind != null && floor != null && number != null) WebStatus.WebTarget(seg[0], floor, kind, number) else null
            }
            else -> WebStatus.parseWebUrl(uri)
        }
        val found = target?.let { t ->
            machinesByRoom[t.roomId]?.firstOrNull { it.floor == t.floor && it.kind == t.kind && it.number == t.number }
        }
        if (target == null || found == null) {
            showMessage("인디스 세탁기 QR 코드가 아니에요")
            return
        }
        selectedRoomId = target.roomId
        requestedMachineId = found.id
    }

    // ---------- 웹 현황 중계 (앱 없는 사람이 QR로 보는 웹 페이지에 현황 올리기) ----------

    /** 이 휴대폰이 웹 현황을 올리는지 (세탁실 센서와 연결된 휴대폰 한 대만 켜 두세요) */
    var webShareOn by mutableStateOf(prefs.getBoolean(WEB_SHARE_KEY, false))
        private set

    /** Firebase Realtime Database 주소 */
    var webDbUrl by mutableStateOf(prefs.getString(WEB_DB_KEY, null) ?: WebStatus.DEFAULT_DB_URL)
        private set

    /** 마지막으로 웹에 올린 시각 (성공한 것만) */
    var webLastSentAt by mutableStateOf<Long?>(null)
        private set

    /** 마지막 전송이 실패했으면 그 이유 */
    var webLastError by mutableStateOf<String?>(null)
        private set

    private var webSending = false
    private var webLastAttemptAt = 0L
    private var webLastSentBody: String? = null

    /** 중계 켜기/끄기. 켤 때 주소가 잘못됐으면 false */
    fun setWebShare(on: Boolean, dbUrl: String): Boolean {
        if (on) {
            val url = WebStatus.normalizeDbUrl(dbUrl)
            if (url == null) {
                webLastError = "https:// 로 시작하는 Firebase 주소를 넣어 주세요"
                return false
            }
            webDbUrl = url
        }
        webShareOn = on
        webLastError = null
        webLastSentBody = null
        webLastAttemptAt = 0L
        prefs.edit().putBoolean(WEB_SHARE_KEY, on).putString(WEB_DB_KEY, webDbUrl).apply()
        return true
    }

    /** 1초마다: 바뀐 게 있으면(최소 5초 간격) 또는 1분마다 한 번 웹에 올림 */
    private fun publishWebIfNeeded() {
        if (!webShareOn || webSending) return
        val url = WebStatus.normalizeDbUrl(webDbUrl) ?: return
        val t = System.currentTimeMillis()
        if (t - webLastAttemptAt < WebStatus.MIN_INTERVAL_MS) return
        val sensorDrivenIds = sensorLinks.filterKeys { sensor.sensor(it)?.isConnected == true }.values.toSet()
        val rooms = WebStatus.buildRooms(this.rooms, machinesByRoom, sensorDrivenIds)
        val body = rooms.toString()
        val sentAt = webLastSentAt
        val changed = body != webLastSentBody
        if (!changed && sentAt != null && t - sentAt < WebStatus.HEARTBEAT_MS) return
        // 실패했을 때는 30초 뒤에 다시 시도
        if (!changed && webLastError != null && t - webLastAttemptAt < 30_000L) return

        webSending = true
        webLastAttemptAt = t
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) { WebStatus.put(url, WebStatus.buildStatus(rooms, t)) }
            webSending = false
            if (!webShareOn) return@launch
            webLastError = error
            if (error == null) {
                webLastSentAt = t
                webLastSentBody = body
            }
        }
    }

    // ---------- 안내 메시지 (토스트) ----------

    data class Message(val serial: Int, val text: String)

    var message by mutableStateOf<Message?>(null)
        private set

    fun showMessage(text: String) {
        message = Message((message?.serial ?: 0) + 1, text)
    }

    // ---------- 추천 기기 (지도) ----------

    /** 지금 건물에서 가장 빨리 쓸 수 있는 세탁기: 빈 기기 → 없으면 가장 빨리 끝나는 기기 */
    fun recommendedWasher(): Machine? {
        val washers = machines.filter { it.kind == MachineKind.WASHER }
        washers.filter { it.displayState(now) == DisplayState.AVAILABLE }
            .minWithOrNull(compareBy({ it.floor }, { it.number }))?.let { return it }
        return washers.filter { it.remainingMillis(now) != null }.minByOrNull { it.remainingMillis(now)!! }
    }

    // ---------- 다음 주 혼잡 예측 ----------

    /**
     * 다음 주 월~일, 6시~24시를 2시간 단위로 나눈 혼잡도(0~1).
     * 실제 서비스에서는 지난 몇 주의 사용 기록으로 계산하고, 프로토타입은 인터뷰에서 들은
     * 패턴(밤 9시 이후·일요일 밤 붐빔, 오전 한산, 주말 낮 증가)으로 만든 예시 데이터예요.
     */
    fun forecast(roomId: String = selectedRoomId): WeekForecast {
        val monday = LocalDate.now().with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        val dates = (0..6).map { monday.plusDays(it.toLong()) }
        val slotStarts = listOf(6, 8, 10, 12, 14, 16, 18, 20, 22)
        val hourBase = listOf(0.10f, 0.22f, 0.28f, 0.34f, 0.33f, 0.40f, 0.55f, 0.82f, 0.92f)
        val rng = SeededGenerator(roomId.hashCode().toLong() + monday.toEpochDay())
        val busy = dates.map { date ->
            val dow = date.dayOfWeek
            FloatArray(slotStarts.size) { i ->
                val h = slotStarts[i]
                var v = hourBase[i]
                when (dow) {
                    DayOfWeek.FRIDAY -> v *= 0.7f
                    DayOfWeek.SATURDAY -> {
                        v *= 0.8f
                        if (h in 10..16) v += 0.30f
                    }
                    DayOfWeek.SUNDAY -> {
                        if (h in 10..16) v += 0.25f
                        if (h >= 18) v *= 1.15f
                    }
                    else -> Unit
                }
                v += (rng.nextInt(0..16) - 8) / 100f
                v.coerceIn(0.05f, 1f)
            }
        }
        return WeekForecast(dates, slotStarts, busy)
    }

    // ---------- 실제 진동 센서 (ESP32 + ADXL335 + 문 센서, 여러 대 가능) ----------

    /** 센서 id → 그 센서 정보로 상태를 바꿀 앱 안의 기기 id. 센서마다 다른 기기에 연결할 수 있음 */
    var sensorLinks by mutableStateOf(mapOf<String, String>())
        private set

    val sensor: SensorHub = SensorHub(app, object : SensorHub.Callbacks {
        override fun onPhaseChanged(sensor: SensorHub.SensorUnit, phase: WashPhase, previous: WashPhase) =
            applySensorPhase(sensor, phase, previous)

        override fun onCollected(sensor: SensorHub.SensorUnit) {
            val id = sensorLinks[sensor.id] ?: return
            val state = machine(id)?.displayState(now) ?: return
            // 수거 대기뿐 아니라, '세탁 끝' 판단 전에 문을 열고 꺼낸 경우(아직 사용 중 표시)도 비움
            if (state == DisplayState.PICKUP || state.isSpinning) {
                cancelNotify(id)
                markCollected(id)
                showMessage("${roomName(id)} ${machine(id)?.name ?: ""} 문 열림 감지 → 빨래를 꺼낸 것으로 처리했어요")
            }
        }

        override fun onMessage(text: String) = showMessage(text)
        override fun onFinalSpin(sensor: SensorHub.SensorUnit, minutesLeft: Int) = applyFinalSpin(sensor, minutesLeft)
    })

    /** 이 센서와 연결된 앱 안의 기기 id */
    fun linkedMachineId(sensorId: String): String? = sensorLinks[sensorId]

    /** 이 기기에 연결된 센서 (없으면 null) */
    fun sensorFor(machine: Machine): SensorHub.SensorUnit? =
        sensorLinks.entries.firstOrNull { it.value == machine.id }?.let { sensor.sensor(it.key) }

    /** 마지막 탈수 시작: 남은 시간을 짧게 고치고 사용자에게 "곧 끝나요" 알림 */
    private fun applyFinalSpin(unit: SensorHub.SensorUnit, minutesLeft: Int) {
        val id = sensorLinks[unit.id] ?: return
        val m = machine(id) ?: return
        val t = System.currentTimeMillis()
        val startedAt = (m.status as? MachineStatus.Running)?.startedAt ?: t
        val course = m.course ?: WashCourse.SENSOR
        update(id) {
            it.copy(status = MachineStatus.Running(startedAt, t + minutesLeft * 60_000L, course))
        }
        notifier.showNow(
            "${m.name} 곧 끝나요",
            "${roomName(id)} ${m.name} 마지막 탈수가 시작됐어요. 약 ${minutesLeft}분 뒤 세탁이 끝나요.",
            Notifier.idFor(id),
        )
        showMessage("${m.name} 마지막 탈수 감지 → 약 ${minutesLeft}분 뒤 끝나요")
        now = t
    }

    /** 센서 하나를 기기에 연결 (machineId가 null이면 연결 해제). 한 기기에는 센서 하나만 */
    fun linkSensor(sensorId: String, machineId: String?) {
        var links = sensorLinks - sensorId
        if (machineId != null) links = links.filterValues { it != machineId } + (sensorId to machineId)
        sensorLinks = links
        // 지금 단계를 바로 반영
        val unit = sensor.sensor(sensorId)
        if (machineId != null && unit != null) applySensorPhase(unit, unit.phase, WashPhase.IDLE)
    }

    fun isSensorLinked(machine: Machine) = machine.id in sensorLinks.values

    /** 센서가 판단한 상태 → 기기 상태 + 세탁 끝 푸시 알림 */
    private fun applySensorPhase(unit: SensorHub.SensorUnit, phase: WashPhase, previous: WashPhase) {
        val id = sensorLinks[unit.id]
        val m = id?.let { machine(it) }
        val t = System.currentTimeMillis()
        when (phase) {
            WashPhase.RUNNING -> {
                if (id == null || m == null || previous.isActive) return
                // 진동이 2분(startSec) 이어진 뒤에 판단하므로 시작 시각은 그만큼 앞으로.
                // 끝나는 시각은 처음 진동부터 기본 50분 (마지막 탈수를 찾으면 그때 고침)
                val startedAt = t - sensor.settings.startSec * 1000L
                update(id) {
                    it.copy(
                        status = MachineStatus.Running(startedAt, startedAt + WashCourse.SENSOR.millis, WashCourse.SENSOR),
                        lastRemindedAt = null,
                    )
                }
            }
            WashPhase.FINAL_SPIN -> Unit // applyFinalSpin에서 처리
            WashPhase.DONE -> {
                // 진동이 멈추면 무조건 푸시 알림
                val name = m?.name ?: "${unit.name} 센서 세탁기"
                val where = id?.let { "${roomName(it)} " } ?: ""
                if (id != null) {
                    notifyMachineIds = notifyMachineIds - id
                    notifier.cancel(id)
                }
                notifier.showNow(
                    "$name 세탁이 끝났어요",
                    "$where$name 진동이 멈췄어요. 빨래를 꺼내 주세요.",
                    Notifier.idFor(id ?: "sensor-${unit.id}"),
                )
                if (id != null && m != null) {
                    update(id) { it.copy(status = MachineStatus.Pickup(t, m.course ?: WashCourse.SENSOR)) }
                }
            }
            WashPhase.IDLE -> Unit
        }
        now = t
    }

    // ---------- 내부 로직 ----------

    private fun finishedMessage(machine: Machine, course: WashCourse) =
        "${machine.name} 세탁이 끝났어요" to
            "${roomName(machine.id)} ${machine.name} · ${course.name} 코스가 끝났어요. 빨래를 꺼내 주세요."

    private fun cancelNotify(id: String) {
        notifyMachineIds = notifyMachineIds - id
        notifier.cancel(id)
    }

    private fun update(id: String, change: (Machine) -> Machine) {
        val roomId = roomIdOf(id) ?: return
        machinesByRoom = machinesByRoom + (roomId to machinesByRoom[roomId]!!.map { if (it.id == id) change(it) else it })
    }

    /** 1초마다 호출: 시간 갱신 + 상태 변화 시뮬레이션 */
    private fun tick() {
        val t = System.currentTimeMillis()
        now = t
        val freed = mutableListOf<Machine>()
        var notify = notifyMachineIds
        var changedAny = false

        // 연결된 센서가 상태를 정하는 기기들 (센서 여러 대)
        val sensorDrivenIds = sensorLinks.filterKeys { sensor.sensor(it)?.isConnected == true }.values.toSet()
        val updated = machinesByRoom.mapValues { (_, list) ->
            list.map { m ->
                val s = m.status
                val sensorDriven = m.id in sensorDrivenIds
                when {
                    // 센서가 아직 돌고 있다고 하면 끝나지 않게 예상 종료 시각을 미룸
                    sensorDriven && s is MachineStatus.Running && s.endsAt <= t + 60_000L -> {
                        changedAny = true
                        m.copy(status = s.copy(endsAt = t + 60_000L))
                    }
                    sensorDriven -> m
                    s is MachineStatus.Running && s.endsAt <= t -> {
                        changedAny = true
                        if (m.id in notify) {
                            // 앱이 살아 있으면 바로 알림 (예약 알림은 취소해서 중복 방지)
                            notify = notify - m.id
                            notifier.cancel(m.id)
                            val (title, body) = finishedMessage(m, s.course)
                            notifier.showNow(title, body, Notifier.idFor(m.id))
                        }
                        m.copy(status = MachineStatus.Pickup(s.endsAt, s.course))
                    }
                    s is MachineStatus.Pickup && !m.startedByMe && t - s.since >= simulatedPickupDelay -> {
                        changedAny = true
                        m.copy(status = MachineStatus.Available, lastRemindedAt = null).also { freed += it }
                    }
                    else -> m
                }
            }
        }
        if (changedAny) machinesByRoom = updated
        notifyMachineIds = notify
        freed.forEach { machineBecameFree(it) }
    }

    /** 기기가 비었을 때: 빈 세탁기 알림 */
    private fun machineBecameFree(machine: Machine) {
        if (machine.kind != MachineKind.WASHER) return
        val roomId = roomIdOf(machine.id) ?: return
        if (notifyWhenFree && roomId == selectedRoomId) {
            val roomName = rooms.firstOrNull { it.id == roomId }?.name ?: "세탁실"
            notifier.showNow("빈 세탁기가 생겼어요", "$roomName ${machine.name}을 지금 쓸 수 있어요.")
        }
    }

    private fun roomIdOf(machineId: String): String? =
        machinesByRoom.entries.firstOrNull { (_, list) -> list.any { it.id == machineId } }?.key

    // ---------- 예시 데이터 (건물마다 3개 층 × 세탁기 2대 (+ SHOW_DRYERS면 건조기 1대)) ----------

    private fun createSampleData(): Map<String, List<Machine>> {
        val rng = SeededGenerator(2026)
        val start = System.currentTimeMillis()
        return rooms.mapIndexed { index, room -> room.id to sampleMachines(index, start, rng) }.toMap()
    }

    private fun sampleMachines(roomIndex: Int, now: Long, rng: SeededGenerator): List<Machine> {
        val list = mutableListOf<Machine>()
        for (floor in 1..3) {
            for (number in 1..2) {
                list += Machine(floor, number, MachineKind.WASHER, washerStatus(now, rng))
            }
            // 건조기를 빼도 다른 기기의 예시 상태가 그대로 나오게 난수는 똑같이 씀
            val dryer = Machine(floor, 1, MachineKind.DRYER, dryerStatus(now, rng))
            if (SHOW_DRYERS) list += dryer
        }
        // 시연용: 모든 건물의 2층 세탁기2는 끝난 지 3분이 넘은 수거 대기 상태
        val overdueMinutes = 4 + roomIndex % 4
        val demo = list.indexOfFirst { it.floor == 2 && it.number == 2 && it.kind == MachineKind.WASHER }
        list[demo] = list[demo].copy(
            status = MachineStatus.Pickup(now - overdueMinutes * 60_000L, WashCourse.washerCourses[roomIndex % 4]),
        )
        return list
    }

    private fun running(course: WashCourse, minutesLeft: Int, now: Long): MachineStatus {
        val endsAt = now + minutesLeft * 60_000L
        return MachineStatus.Running(endsAt - course.millis, endsAt, course)
    }

    private fun washerStatus(now: Long, rng: SeededGenerator): MachineStatus {
        val course = rng.pick(WashCourse.washerCourses)
        return when (rng.nextInt(0..9)) {
            0, 1, 2 -> MachineStatus.Available
            3, 4, 5, 6 -> running(course, rng.nextInt(8..(course.minutes - 2)), now)
            7, 8 -> running(course, rng.nextInt(1..4), now)
            else -> MachineStatus.Pickup(now - rng.nextInt(0..1) * 60_000L, course)
        }
    }

    private fun dryerStatus(now: Long, rng: SeededGenerator): MachineStatus =
        when (rng.nextInt(0..9)) {
            0, 1, 2, 3 -> running(WashCourse.DRY_STANDARD, rng.nextInt(3..45), now)
            4, 5, 6, 7 -> MachineStatus.Available
            8 -> MachineStatus.Broken
            else -> MachineStatus.Pickup(now - 60_000L, WashCourse.DRY_STANDARD)
        }

    override fun onCleared() {
        sensor.stopAllRecordings()
        sensor.disconnectAll()
    }

    private companion object {
        const val FAVORITES_KEY = "favoriteMachines"
        const val WEB_SHARE_KEY = "webShareOn"
        const val WEB_DB_KEY = "webDbUrl"
    }
}

/** 다음 주 혼잡 예측 결과. busy[요일][시간대] = 0(한산) ~ 1(붐빔) */
class WeekForecast(val dates: List<LocalDate>, val slotStarts: List<Int>, val busy: List<FloatArray>) {
    fun dayLabel(day: Int): String =
        listOf("월", "화", "수", "목", "금", "토", "일")[dates[day].dayOfWeek.value - 1]

    fun dateLabel(day: Int): String = "${dates[day].monthValue}/${dates[day].dayOfMonth}"

    fun slotLabel(slot: Int): String = "${slotStarts[slot]}~${slotStarts[slot] + 2}시"

    /** 예상 대기 시간(분) */
    fun waitMinutes(day: Int, slot: Int): Int {
        val v = busy[day][slot]
        return if (v < 0.35f) 0 else (v * v * 45).toInt()
    }

    fun levelLabel(v: Float) = when {
        v < 0.35f -> "한산"
        v < 0.65f -> "보통"
        else -> "붐빔"
    }

    /** (요일, 시간대) 중 가장 붐비는 칸 */
    fun busiest(): Pair<Int, Int> = cells().maxBy { busy[it.first][it.second] }

    /** 8시~22시 사이에서 가장 한산한 칸 */
    fun quietest(): Pair<Int, Int> =
        cells().filter { slotStarts[it.second] in 8..20 }.minBy { busy[it.first][it.second] }

    private fun cells() = dates.indices.flatMap { d -> slotStarts.indices.map { d to it } }

    val rangeLabel: String
        get() = "${dateLabel(0)}~${dateLabel(6)}"
}
