// 웹 현황 페이지 설정 (이 파일만 고치면 돼요)
window.INDIS_CONFIG = {
  // Firebase Realtime Database 주소. Firebase 콘솔 → Realtime Database 맨 위에 보이는 주소를 그대로 붙여 넣으세요.
  // 예: "https://indis-laundry-default-rtdb.asia-southeast1.firebasedatabase.app"
  // 앱의 '진동 센서 → 웹 현황 중계'에 넣는 주소와 같아야 해요.
  dbUrl: "",

  // 안드로이드 앱 내려받기 링크 (GitHub Releases 고정 링크)
  apkUrl: "https://github.com/cheetahisdancing/indis-laundry/releases/download/android-latest/Indis.apk",

  // 몇 초마다 새 현황을 받아 올지
  pollSeconds: 10,
};
