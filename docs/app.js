// 인디스 웹 현황 페이지
// 세탁기 QR: https://<주소>/?r=dorm1&m=1-washer-1  (r = 건물, m = 층-종류-번호)
// 데이터: Firebase Realtime Database의 /status/rooms/{건물} (센서와 연결된 '중계 휴대폰' 앱이 올림)
// 데이터베이스는 누구나 쓸 수 있게 열려 있으므로, 받은 값은 항상 textContent로만 화면에 넣어요 (HTML로 넣지 않음).
(function () {
  "use strict";

  var config = window.INDIS_CONFIG || {};
  var DB_URL = String(config.dbUrl || "").replace(/\/+$/, "");
  var POLL_MS = Math.max(5, Number(config.pollSeconds) || 10) * 1000;

  // 앱(LaundryStore)과 같은 건물 목록
  var ROOMS = [];
  for (var n = 1; n <= 10; n++) ROOMS.push({ id: "dorm" + n, name: "생활관 " + n + "동" });
  for (var f = 1; f <= 3; f++) ROOMS.push({ id: "female" + f, name: "여사 " + f + "동" });

  // 앱(Models)과 같은 기준
  var SOON_MS = 5 * 60 * 1000;      // 5분 이하 남으면 '곧 끝남'
  var STALE_MS = 3 * 60 * 1000;     // 중계 휴대폰이 3분 넘게 조용하면 경고
  var STATES = {
    available: { label: "사용 가능", color: "var(--available)" },
    running: { label: "사용 중", color: "var(--running)" },
    soon: { label: "곧 끝남", color: "var(--soon)" },
    pickup: { label: "수거 대기", color: "var(--pickup)" },
    broken: { label: "고장", color: "var(--broken)" },
    unknown: { label: "정보 없음", color: "var(--unknown)" },
  };
  var KIND_LABEL = { washer: "세탁기", dryer: "건조기" };

  var params = new URLSearchParams(location.search);
  var roomId = params.get("r") || "";
  var machineKey = params.get("m") || "";
  if (!ROOMS.some(function (r) { return r.id === roomId; })) {
    roomId = ROOMS[0].id;
    machineKey = "";
  }

  var data = null;          // 마지막으로 받은 건물 데이터
  var lastError = null;
  var loadedOnce = false;
  var $ = function (id) { return document.getElementById(id); };

  // ---------- 계산 ----------

  function num(v) { return typeof v === "number" && isFinite(v) ? v : null; }
  function str(v, max) { return typeof v === "string" ? v.slice(0, max || 40) : ""; }

  function parseKey(key) {
    var m = /^(\d{1,2})-(washer|dryer)-(\d{1,2})$/.exec(key || "");
    return m ? { floor: +m[1], kind: m[2], number: +m[3] } : null;
  }

  function machineName(m) { return m.floor + "층 " + (KIND_LABEL[m.kind] || "세탁기") + m.number; }

  /** 화면에 보여줄 상태 (앱의 displayState와 같음) */
  function view(raw, now) {
    var s = raw ? str(raw.state, 12) : "";
    var startedAt = raw && num(raw.startedAt), endsAt = raw && num(raw.endsAt), since = raw && num(raw.since);
    var v = { state: "unknown", left: null, progress: null, pickupSince: null, course: raw ? str(raw.course, 20) : "" };
    if (s === "available" || s === "broken") v.state = s;
    else if (s === "pickup") { v.state = "pickup"; v.pickupSince = since; }
    else if (s === "running" && endsAt !== null) {
      var left = endsAt - now;
      if (left <= 0) { v.state = "pickup"; v.pickupSince = endsAt; }
      else {
        v.state = left <= SOON_MS ? "soon" : "running";
        v.left = left;
        if (startedAt !== null && endsAt > startedAt) {
          v.progress = Math.min(1, Math.max(0, (now - startedAt) / (endsAt - startedAt)));
        }
      }
    }
    return v;
  }

  function minutesText(ms) { return Math.max(1, Math.ceil(ms / 60000)) + "분"; }

  function clockText(ms) {
    var total = Math.ceil(ms / 1000);
    var h = Math.floor(total / 3600), m = Math.floor((total % 3600) / 60), s = total % 60;
    var pad = function (x) { return (x < 10 ? "0" : "") + x; };
    return h > 0 ? h + ":" + pad(m) + ":" + pad(s) : pad(m) + ":" + pad(s);
  }

  function statusText(v, now) {
    switch (v.state) {
      case "running": return "사용 중 · " + minutesText(v.left) + " 남음";
      case "soon": return "곧 끝남 · " + minutesText(v.left);
      case "pickup":
        if (v.pickupSince === null) return "수거 대기";
        var mins = Math.floor((now - v.pickupSince) / 60000);
        return mins < 1 ? "수거 대기 · 방금 끝남" : "수거 대기 · " + mins + "분째";
      default: return STATES[v.state].label;
    }
  }

  function ago(ms) {
    if (ms < 60000) return "방금";
    if (ms < 3600000) return Math.floor(ms / 60000) + "분 전";
    return Math.floor(ms / 3600000) + "시간 전";
  }

  /** 데이터의 기기 목록 (층 → 세탁기/건조기 → 번호 순) */
  function machines() {
    var list = [];
    var raw = data && data.machines && typeof data.machines === "object" ? data.machines : {};
    Object.keys(raw).forEach(function (key) {
      var k = parseKey(key);
      if (k) list.push({ key: key, floor: k.floor, kind: k.kind, number: k.number, raw: raw[key] });
    });
    list.sort(function (a, b) {
      return a.floor - b.floor || (a.kind === b.kind ? 0 : a.kind === "washer" ? -1 : 1) || a.number - b.number;
    });
    return list;
  }

  // ---------- 그리기 ----------

  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text !== undefined) e.textContent = text;
    return e;
  }

  function roomName(id) {
    var r = ROOMS.filter(function (x) { return x.id === id; })[0];
    return r ? r.name : "세탁실";
  }

  function render() {
    var now = Date.now();
    var list = machines();
    $("title").textContent = roomName(roomId) + " 세탁실";
    document.title = "인디스 · " + roomName(roomId) + " 세탁실";

    // 안내 문구
    var banner = $("banner");
    var updatedAt = data ? num(data.updatedAt) : null;
    var msg = "", isError = false;
    if (!DB_URL) { msg = "아직 현황 서버가 연결되지 않았어요. (docs/config.js의 dbUrl을 채워 주세요)"; isError = true; }
    else if (lastError && !loadedOnce) { msg = "현황을 불러오지 못했어요. 잠시 뒤 다시 시도해 주세요."; isError = true; }
    else if (loadedOnce && (!data || list.length === 0)) msg = "이 세탁실은 아직 현황 정보가 없어요.";
    else if (updatedAt !== null && now - updatedAt > STALE_MS) {
      msg = "현황이 " + ago(now - updatedAt) + " 정보예요. 세탁실 중계 휴대폰이 꺼져 있을 수 있어요.";
    }
    banner.textContent = msg;
    banner.className = "banner" + (isError ? " error" : "") + (msg ? "" : " hidden");

    $("updated").textContent = updatedAt !== null
      ? "마지막 업데이트: " + ago(Math.max(0, now - updatedAt))
      : (loadedOnce || !DB_URL ? "업데이트 기록 없음" : "현황을 불러오는 중…");

    renderHero(list, now);
    renderSummary(list, now);
    renderList(list, now);
  }

  function renderHero(list, now) {
    var hero = $("hero");
    var key = parseKey(machineKey);
    if (!key) { hero.classList.add("hidden"); return; }
    hero.classList.remove("hidden");
    var found = list.filter(function (m) { return m.key === machineKey; })[0];
    var raw = found ? found.raw : null;
    var v = view(raw, now);
    var st = STATES[v.state];

    $("hero-where").textContent = roomName(roomId) + " · QR로 연 기기";
    $("hero-name").textContent = machineName(key);
    var chip = $("hero-chip");
    chip.textContent = st.label;
    chip.style.background = st.color;

    var big = "–", small = "", progress = 0;
    var detail = "", sub = "";
    if (v.state === "running" || v.state === "soon") {
      big = clockText(v.left); small = "남음"; progress = v.progress === null ? 0 : v.progress;
      var endAt = new Date(now + v.left);
      detail = "약 " + minutesText(v.left) + " 뒤 끝나요 (" +
        endAt.getHours() + ":" + (endAt.getMinutes() < 10 ? "0" : "") + endAt.getMinutes() + "쯤)";
      if (v.course) sub = v.course + " 코스";
    } else if (v.state === "pickup") {
      big = v.pickupSince === null ? "끝" : (Math.floor((now - v.pickupSince) / 60000) + "분");
      small = v.pickupSince === null ? "" : "끝난 지"; progress = 1;
      detail = "세탁이 끝났어요. 빨래를 꺼내면 바로 쓸 수 있어요.";
    } else if (v.state === "available") {
      big = "OK"; small = "지금 사용 가능"; progress = 1;
      detail = "지금 바로 쓸 수 있어요.";
    } else if (v.state === "broken") {
      big = "!"; small = "고장"; detail = "고장 신고가 들어온 기기예요.";
    } else {
      detail = "이 기기의 현황 정보가 아직 없어요.";
    }
    if (raw && raw.sensor === true) sub = (sub ? sub + " · " : "") + "진동 센서로 실시간 확인 중";

    $("ring-big").textContent = big;
    $("ring-small").textContent = small;
    var bar = $("ring-bar");
    bar.style.stroke = st.color;
    bar.style.strokeDashoffset = String(301.6 * (1 - progress));
    $("hero-detail").textContent = detail;
    $("hero-sub").textContent = sub;
  }

  function renderSummary(list, now) {
    var washers = list.filter(function (m) { return m.kind === "washer"; });
    var box = $("summary");
    if (washers.length === 0) { box.classList.add("hidden"); return; }
    box.classList.remove("hidden");
    var free = 0, soonest = null;
    washers.forEach(function (m) {
      var v = view(m.raw, now);
      if (v.state === "available") free++;
      if (v.left !== null && (soonest === null || v.left < soonest)) soonest = v.left;
    });
    $("sum-free").textContent = free + "대";
    $("sum-soonest").textContent = free > 0 ? "지금 바로" : soonest !== null ? minutesText(soonest) : "정보 없음";
  }

  function renderList(list, now) {
    var box = $("list");
    box.textContent = "";
    $("list-title").classList.toggle("hidden", list.length === 0);
    var floors = [];
    list.forEach(function (m) { if (floors.indexOf(m.floor) < 0) floors.push(m.floor); });
    floors.forEach(function (floor) {
      box.appendChild(el("div", "floor", floor + "층"));
      var grid = el("div", "grid");
      list.filter(function (m) { return m.floor === floor; }).forEach(function (m) {
        var v = view(m.raw, now);
        var tile = el("a", "tile" + (m.key === machineKey ? " me" : ""));
        tile.href = "?r=" + encodeURIComponent(roomId) + "&m=" + encodeURIComponent(m.key);
        tile.appendChild(el("div", "t-name", machineName(m)));
        var state = el("div", "t-state", statusText(v, now));
        state.style.color = STATES[v.state].color;
        tile.appendChild(state);
        var subText = v.course && (v.state === "running" || v.state === "soon") ? v.course + " 코스" : "";
        if (m.raw && m.raw.sensor === true) subText = (subText ? subText + " · " : "") + "센서 연결";
        if (subText) tile.appendChild(el("div", "t-sub", subText));
        grid.appendChild(tile);
      });
      box.appendChild(grid);
    });
  }

  // ---------- 데이터 받기 ----------

  function load() {
    if (!DB_URL) { render(); return; }
    fetch(DB_URL + "/status/rooms/" + encodeURIComponent(roomId) + ".json", { cache: "no-store" })
      .then(function (res) {
        if (!res.ok) throw new Error("HTTP " + res.status);
        return res.json();
      })
      .then(function (json) {
        data = json && typeof json === "object" ? json : null;
        lastError = null;
        loadedOnce = true;
        render();
      })
      .catch(function (err) {
        lastError = err;
        render();
      });
  }

  // ---------- 시작 ----------

  var select = $("room");
  ROOMS.forEach(function (r) {
    var o = el("option", "", r.name);
    o.value = r.id;
    if (r.id === roomId) o.selected = true;
    select.appendChild(o);
  });
  select.addEventListener("change", function () {
    location.search = "?r=" + encodeURIComponent(select.value);
  });

  var key = parseKey(machineKey);
  $("open-app").href = key
    ? "indis://machine/" + roomId + "/" + key.floor + "/" + key.kind + "/" + key.number
    : "indis://machine/" + roomId + "/1/washer/1";
  if (config.apkUrl) $("get-app").href = config.apkUrl; else $("get-app").classList.add("hidden");

  render();
  load();
  setInterval(render, 1000);
  setInterval(load, POLL_MS);
  document.addEventListener("visibilitychange", function () { if (!document.hidden) load(); });
})();
