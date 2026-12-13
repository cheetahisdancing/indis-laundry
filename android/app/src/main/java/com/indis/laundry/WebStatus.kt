package com.indis.laundry

import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 앱이 없는 사람도 세탁기 QR을 찍으면 웹에서 현황을 보게 하는 부분.
 *
 * 흐름: 세탁실 센서와 연결된 '중계 휴대폰'의 인디스 앱 → (Wi-Fi/LTE) → Firebase Realtime Database
 *       → 웹 페이지(docs/, GitHub Pages)가 10초마다 읽어서 보여줌.
 * ESP32는 그대로 블루투스로 휴대폰에만 보내요. (기숙사 Wi-Fi 로그인은 휴대폰이 대신 함)
 * iOS는 WebStatus.swift에 같은 내용이 있어요.
 */
object WebStatus {
    /** 웹 현황 페이지 주소 (GitHub Pages, 끝에 / 포함). QR에 이 주소가 들어가요 */
    const val WEB_BASE_URL = "https://cheetahisdancing.github.io/indis-laundry/"

    /** Firebase Realtime Database 기본 주소. 비워 두면 앱의 '진동 센서 → 웹 현황 중계'에서 입력 */
    const val DEFAULT_DB_URL = ""

    /** 바뀐 게 있어도 이 간격보다 자주 보내지 않음 */
    const val MIN_INTERVAL_MS = 5_000L

    /** 바뀐 게 없어도 이 간격마다 '살아 있음'을 보냄 (웹은 3분 넘게 소식이 없으면 경고) */
    const val HEARTBEAT_MS = 60_000L

    /** 기기 키: "1-washer-2" (층-종류-번호) */
    fun machineKey(m: Machine) = "${m.floor}-${m.kind.name.lowercase()}-${m.number}"

    /** 세탁기 QR에 넣을 웹 주소 */
    fun webUrl(roomId: String, m: Machine) = "${WEB_BASE_URL}?r=$roomId&m=${machineKey(m)}"

    /** 웹 주소 QR이면 (건물, 층, 종류, 번호) */
    fun parseWebUrl(uri: Uri): WebTarget? {
        val base = Uri.parse(WEB_BASE_URL)
        if (uri.scheme != "https" || uri.host != base.host) return null
        val roomId = uri.getQueryParameter("r") ?: return null
        val parts = uri.getQueryParameter("m")?.split("-") ?: return null
        if (parts.size != 3) return null
        val kind = MachineKind.entries.firstOrNull { it.name.lowercase() == parts[1] } ?: return null
        val floor = parts[0].toIntOrNull() ?: return null
        val number = parts[2].toIntOrNull() ?: return null
        return WebTarget(roomId, floor, kind, number)
    }

    data class WebTarget(val roomId: String, val floor: Int, val kind: MachineKind, val number: Int)

    /** 입력한 주소를 정리 (끝의 / 와 .json 제거). https가 아니면 null */
    fun normalizeDbUrl(raw: String): String? {
        val trimmed = raw.trim().removeSuffix(".json").trimEnd('/')
        if (!trimmed.startsWith("https://") || trimmed.length <= "https://".length) return null
        return trimmed
    }

    /**
     * 웹에 올릴 현황 (updatedAt 제외).
     * { "rooms": { "dorm1": { "name": "생활관 1동", "machines": { "1-washer-1": {...} } } } }
     */
    fun buildRooms(
        rooms: List<LaundryRoom>,
        machinesByRoom: Map<String, List<Machine>>,
        sensorDrivenIds: Set<String>,
    ): JSONObject {
        val out = JSONObject()
        for (room in rooms) {
            val machines = JSONObject()
            for (m in machinesByRoom[room.id].orEmpty()) {
                machines.put(machineKey(m), machineJson(m, m.id in sensorDrivenIds))
            }
            out.put(room.id, JSONObject().put("name", room.name).put("machines", machines))
        }
        return out
    }

    private fun machineJson(m: Machine, sensor: Boolean): JSONObject {
        val o = JSONObject()
            .put("floor", m.floor)
            .put("kind", m.kind.name.lowercase())
            .put("number", m.number)
            .put("name", m.name)
            .put("sensor", sensor)
        when (val s = m.status) {
            MachineStatus.Available -> o.put("state", "available")
            MachineStatus.Broken -> o.put("state", "broken")
            is MachineStatus.Running -> o.put("state", "running")
                .put("startedAt", s.startedAt)
                .put("endsAt", s.endsAt)
                .put("course", s.course.name)
            is MachineStatus.Pickup -> {
                o.put("state", "pickup").put("since", s.since)
                s.course?.let { o.put("course", it.name) }
            }
        }
        return o
    }

    /** 각 건물에 같은 updatedAt을 넣어서 /status 전체 JSON 만들기 */
    fun buildStatus(rooms: JSONObject, updatedAt: Long): JSONObject {
        val withTime = JSONObject()
        rooms.keys().forEach { id -> withTime.put(id, JSONObject(rooms.getJSONObject(id).toString()).put("updatedAt", updatedAt)) }
        return JSONObject().put("updatedAt", updatedAt).put("rooms", withTime)
    }

    /** {dbUrl}/status.json 에 PUT (백그라운드 스레드에서 호출). 실패하면 이유 문구를 돌려줌 */
    fun put(dbUrl: String, body: JSONObject): String? = try {
        val conn = URL("$dbUrl/status.json").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "PUT"
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            when {
                code in 200..299 -> null
                code == 401 || code == 403 -> "서버가 거절했어요 (권한 규칙 확인, $code)"
                code == 404 -> "주소를 찾을 수 없어요 (404)"
                else -> "서버 오류 ($code)"
            }
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        "인터넷 연결을 확인해 주세요 (${e.javaClass.simpleName})"
    }
}
