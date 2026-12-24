# 인디스 INDIS · 기숙사 세탁실 실시간 현황

세탁기에 붙인 진동 센서와 문 센서로 **세탁이 실제로 언제 끝나는지** 알아내서, 세탁실에 가지 않아도 휴대폰으로 볼 수 있게 하는 시제품이에요.
POSTECH 인간중심디자인 스튜디오(2026년 가을, 마은정 교수) 세탁실 팀의 최종 프로젝트입니다.

> **In English.** INDIS shows POSTECH dormitory residents whether a washer is free and when a load will really end.
> An ESP32 board reads a vibration sensor (ADXL335) and a door sensor (MC-38) taped to the washer and sends the readings over Bluetooth to an iOS or Android app, which detects the end of the cycle.
> It was tested on one dormitory washer in December 2026. Washers without a sensor show example data, and the web status page is coded but not live.
> See [How it works](#작동-방식), [Repository layout](#폴더-구조) and [Known limits](#아직-안-되는-것).

![앱 화면: 층별 현황, 혼잡 예측, 코스 선택](images/app.jpg)

## 지금 어디까지 됐나요

| 부분 | 상태 |
| --- | --- |
| ESP32 센서 보드 (진동 + 문) | 동작. 기숙사 LG 세탁기 1대에서 시험 |
| 세탁 시작·마지막 탈수·종료 판단 | 동작. iOS와 안드로이드가 같은 규칙을 써요. 센서 시험은 안드로이드 휴대폰으로 했어요 |
| 센서와 연결한 세탁기의 현황·알림 | 동작. 단, 센서와 블루투스로 연결된 휴대폰에서만 보여요 |
| 센서가 없는 세탁기 | **예시 데이터** |
| 다음 주 혼잡 예측 | **예시 데이터** (인터뷰에서 들은 패턴으로 만듦) |
| 'N명 보는 중' | **시뮬레이션** |
| 세탁물 주인에게 알림 | 버튼만 있음. 알림은 누른 휴대폰에 대신 떠요 |
| 앱 없이 웹으로 보기 | 코드만 있음. 데이터베이스와 GitHub Pages를 켜지 않아 **아직 열리지 않아요** |
| 건조기 | 숨김. 진동이 약하고 일정해서 작동 여부를 알기 어려워요 |

## 작동 방식

![시스템 구조: 센서에서 ESP32를 거쳐 앱까지](images/architecture.png)

1. ESP32가 진동 3축을 1초에 100번 읽고, 10개씩 묶어 문 상태와 함께 블루투스(BLE)로 보내요.
2. 앱이 최근 2초의 진동에서 **세기(RMS)** 와 **주된 진동수**(0.5~25Hz)를 0.5초마다 계산해요.
3. 그 값이 얼마나 오래 이어지는지로 상태를 정해요.

![네 가지 상태와 바뀌는 조건](images/states.png)

| 바뀌는 순간 | 조건 | 앱이 하는 일 |
| --- | --- | --- |
| 사용 가능 → 사용 중 | 진동이 2분 이어짐 (10초까지 끊기는 건 봐줌) | 처음 진동부터 50분 뒤 끝난다고 우선 예상 |
| 사용 중 → 곧 끝남 | 10~18Hz의 강한 진동(진동 기준의 2배 이상)이 45초 이어짐 = 마지막 탈수 | 남은 시간을 5분으로 고치고 알림 |
| 곧 끝남 → 수거 대기 | 마지막 탈수 뒤 60초 동안 진동 없음. 마지막 탈수를 못 찾았으면 300초 | 세탁 끝 알림 |
| 수거 대기 → 사용 가능 | 문이 열림 | 빨래를 꺼낸 것으로 처리 |

- 센서 화면에는 같은 상태가 `대기 / 세탁 중 / 마지막 탈수 / 세탁 끝 · 수거 대기`로 나와요.
- '세탁 끝' 판단 전이라도 진동이 멈춘 지 10초(마지막 탈수를 못 찾았으면 60초)가 지난 뒤 문이 열리면 꺼낸 것으로 봐요.
- 처음에는 세탁·헹굼·탈수를 나눠 보려고 했지만 몇 초마다 바뀌어서, 이용자에게 필요한 네 가지로 줄였어요.

## 시험 결과 (2026년 12월, 세탁기 1대)

![40분 세탁의 진동 기록](images/vibration.png)

- 세탁 6번을 기록했고, 그중 5번에서 마지막 탈수가 약 12~14Hz로 6분쯤 이어졌어요. 다른 구간에서는 이 진동수가 36초를 넘지 않아서 기준을 45초로 정했어요.
- 1번은 이 패턴이 나타나지 않았어요. 그래서 5분 동안 진동이 없으면 끝난 것으로 보는 규칙이 따로 있어요.
- 마지막 탈수를 찾은 뒤에는 앱의 남은 시간이 세탁기 표시와 약 1분 안에서 맞았어요. 시작할 때는 약 3분 길게 예상했어요.
- 비교 대상이 세탁기 화면이고 세탁기도 한 대라서, 앱이 세탁기 화면보다 정확하다는 뜻은 아니에요.

## 센서 만들기 (ESP32 + ADXL335 + MC-38)

| 부품 | 연결 |
| --- | --- |
| ADXL335 | X→34, Y→35, Z→32, VCC→3V3, GND→GND |
| MC-38 문 센서 | 한쪽 27, 다른 쪽 GND |

1. Arduino IDE에서 보드를 "ESP32 Dev Module"로 고르고 `firmware/indis_sensor/indis_sensor.ino`를 올려요. 시리얼 모니터는 115200이에요.
2. 앱 홈 → **진동 센서** → 센서 찾기. 10초 동안 찾은 센서를 모두 연결해요.
3. **앱의 세탁기와 연결**에서 이 센서를 붙인 세탁기를 골라요.
4. **판단 기준을 꼭 맞추세요.** 기본값은 0.05g인데, 시험한 세탁기의 마지막 탈수는 약 0.03g였어요.
   - 세탁기가 멈춰 있을 때 "지금 상태로 보정"을 누르거나 슬라이더(0.01~0.30g)로 바꿔요.
   - 마지막 탈수는 기준의 **2배** 이상이어야 잡혀요. 0.03g인 세탁기라면 기준을 0.015g 이하로 두어야 해요. 보정 버튼은 0.02g 밑으로 내려가지 않으니 이때는 슬라이더를 쓰세요.

더 알아 두면 좋은 것

- **문 센서 방향**: 자석이 붙으면 27번 핀이 LOW이고 펌웨어는 문 값 1을 보내요. 앱이 1을 닫힘으로 읽어요.
  문이 반대로 보이면 펌웨어 대신 앱의 `INVERT_DOOR`(`SensorLink.kt`) / `invertDoor`(`SensorLink.swift`)를 바꾸세요.
- **센서 여러 대**: 이름이 칩마다 달라요(`INDIS-XXXX`). 직접 정하려면 `SENSOR_NAME`에 INDIS로 시작하는 이름을 넣으세요. 분석·기록·세탁기 연결은 센서마다 따로 해요.
- **기록**: 100Hz 원본 값, 분석 결과, 직접 고른 정답 라벨을 CSV로 저장해요. 1시간마다 새 파일로 나뉘고, 센서 화면의 공유 버튼으로 내보내요.

## 안드로이드에서 실행하기

1. 휴대폰에서 아래 링크를 열어 `Indis.apk`를 받습니다. `main`에 올릴 때마다 GitHub Actions가 새로 빌드해 **Releases → `android-latest`** 에 올려요.
   `https://github.com/cheetahisdancing/indis-laundry/releases/download/android-latest/Indis.apk`
2. 받은 파일을 눌러 설치합니다. 처음이면 "출처를 알 수 없는 앱 설치 허용"을 켜 달라고 나와요.
3. 알림 버튼을 처음 누를 때 알림 권한을 물어봐요. 허용해야 끝남/빈 세탁기 알림이 떠요.

- Android 8.0 이상에서 동작해요.
- PC에서 직접 빌드하려면 Android Studio로 `android` 폴더를 열고 ▶ 를 누르세요.
- 화면·동작은 iOS 버전과 같아요.

## iPhone에서 실행하기 (Mac 필요)

1. Mac에 **Xcode 16 이상**을 설치합니다. (App Store)
2. `Indis.xcodeproj`를 더블클릭해서 엽니다.
3. 위쪽 기기 선택에서 **iPhone 16** 같은 시뮬레이터를 고릅니다.
4. **⌘R** (또는 ▶ 버튼)을 누르면 시뮬레이터에서 앱이 실행돼요.

- 시뮬레이터 실행에는 Apple 개발자 계정이 필요 없습니다.
- 실제 iPhone에 설치하려면 `Signing & Capabilities`에서 본인 Apple ID 팀을 고르세요.
- 코드만 보고 싶으면 `HomeView.swift`를 열고 오른쪽 **Canvas**(Preview)를 켜도 됩니다.
- 블루투스 센서와 카메라(QR 스캔)는 **실제 iPhone**에서만 동작해요. 시뮬레이터에서는 현황·지도·혼잡 예측·시연용 센서 화면까지 볼 수 있어요.

### Mac 없이 브라우저에서 보기

1. 이 저장소를 Fork하거나, 새 저장소에 폴더 전체를 올립니다. (`.github` 폴더 포함 / **공개 저장소면 무료**)
2. 올리면 `Actions` 탭에서 **iOS Simulator Build**가 자동으로 돌아갑니다. (5~10분)
   - 초록 체크 = 빌드 성공. 빨간 X면 로그의 오류 메시지를 확인하세요.
3. 끝난 실행을 눌러 아래 **Artifacts**에서 `Indis-simulator`를 받습니다. 받은 zip 안에 `Indis-simulator.zip`이 들어 있어요. 이 안쪽 zip을 씁니다.
4. [appetize.io](https://appetize.io)에 가입하고 `Indis-simulator.zip`을 업로드하면, 브라우저에서 iPhone 화면으로 앱을 직접 눌러볼 수 있어요. 공유 링크로 팀원·사용자 테스트에도 쓸 수 있습니다. (무료 플랜은 사용 시간 제한이 있어요)

## 폴더 구조

```
firmware/indis_sensor/     ESP32 펌웨어 (센서 읽기, BLE 전송)
Indis/                     iOS 앱 (SwiftUI)
android/app/src/main/      안드로이드 앱 (Kotlin, Jetpack Compose)
docs/                      웹 현황 페이지 (GitHub Pages용, 아직 켜지 않음)
firebase/                  웹 현황용 데이터베이스 규칙
.github/workflows/         iOS·안드로이드 자동 빌드
images/                    이 README의 그림
```

두 앱은 파일 이름과 역할이 거의 같아요.

| 하는 일 | iOS `Indis/` | 안드로이드 `com/indis/laundry/` |
| --- | --- | --- |
| 앱 시작 | `IndisApp.swift` | `MainActivity.kt`, `IndisApp.kt` |
| 기기·상태·코스, 남은 시간 | `Models.swift` | `Models.kt` |
| 앱 전체 상태, 센서 → 화면 연결, 예시 데이터 | `LaundryStore.swift` | `LaundryStore.kt` |
| **진동 분석과 상태 판단** | `VibrationAnalyzer.swift` | `VibrationAnalyzer.kt` |
| 블루투스 연결, 패킷 풀기 | `SensorLink.swift` | `SensorLink.kt` |
| 센서별 분석·CSV 기록 | `SensorHub.swift` | `SensorHub.kt` |
| 센서 화면 (그래프, 보정, 기록) | `SensorView.swift` | `SensorScreen.kt` |
| 홈, 기기 카드 | `HomeView.swift`, `MachineCard.swift` | `HomeScreen.kt`, `MachineCard.kt` |
| 기기 상세 | `MachineDetailView.swift` | `MachineDetail.kt` |
| 층별 지도 | `MapView.swift` | `MapScreen.kt` |
| 혼잡 예측 | `ForecastView.swift` | `ForecastScreen.kt` |
| QR 코드 | `QRViews.swift` | `QrCode.kt` |
| 알림 | `NotificationManager.swift` | `Notifier.kt` |
| 웹 현황 올리기 | `WebStatus.swift` | `WebStatus.kt` |
| 색과 아이콘 | `Theme.swift` | `Theme.kt` |

자주 바꾸는 곳: 건물 목록과 예시 데이터는 `LaundryStore`, '곧 끝남'(5분)·주인 알림(3분)·코스 시간은 `Models`, 판단 기준은 `VibrationAnalyzer`의 `AnalyzerSettings`예요. 두 앱을 같이 고쳐 주세요.

## 시연 시나리오

센서 없이도 예시 데이터로 해 볼 수 있어요.

건물: 생활관 1~10동, 여사 1~3동. 건물마다 1~3층, 층마다 세탁기 2대(세탁기1·2) + 건조기 1대.
건조기는 진동으로 작동 여부를 알기 어려워서 지금은 앱에서 숨겨 두었어요. 다시 보이게 하려면
`Indis/Models.swift`의 `showDryers`, `android/.../Models.kt`의 `SHOW_DRYERS`를 `true`로 바꾸세요.
세탁 코스: 강력 45분 · 표준 40분 · 합성 42분 · 울 43분 (건조기는 표준 건조 50분, 시연용 데모 1분 코스 별도)

| 해 볼 것 | 방법 | 확인할 점 |
| --- | --- | --- |
| 세탁실 현황 보기 | 앱 실행 | 층별로 기기 상태·코스·남은 시간이 1초마다 갱신, 작동 중인 기기는 드럼이 회전 |
| 기숙사 바꾸기 | 상단 `생활관 1동 세탁실 · 변경` | 건물마다 다른 현황 |
| 세탁 시작 | 사용 가능한 세탁기 → 코스 선택 (`데모 · 1분`이면 1분 뒤 끝남) | 코스 이름 표시, 드럼 회전, 끝나면 `수거 대기` |
| 끝나면 알림 | 사용 중인 기기 → `끝나면 알림 받기` | 끝나는 시각에 알림 배너 |
| 주인에게 알림 | `3분 초과` 표시가 붙은 기기(모든 건물의 `2층 세탁기2`) → `세탁물 주인에게 알림 보내기` | 주인이 받을 알림이 이 기기에 표시됨, 1분 동안 다시 못 보냄 |
| 빨래 꺼내기 | `수거 대기` 기기 → `빨래 꺼냈어요` | `사용 가능`으로 바뀜 |
| 즐겨찾기 | 기기 상세 → 왼쪽 위 별 | 홈 맨 위 `즐겨찾는 기기`에 건물 이름과 함께 실시간 상태 표시 (다른 동을 보고 있어도 보임, 앱을 다시 켜도 유지) |
| 빈 세탁기 알림 | 하단 `빈 세탁기 생기면 알림 받기` | 보고 있는 건물에 세탁기가 비면 알림 |
| 고장 신고 | 기기 상세 → `고장 신고` | 회색 `고장` 타일로 바뀜 |

- 끝난 지 3분이 안 된 기기는 남은 대기 시간이 표시되고, 3분이 지나면 주인 알림 버튼이 열려요.
- 다른 사람 빨래는 수거 대기 8분이 지나면 "누군가 꺼내 간 것"으로 자동 처리돼요. 내가 넣은 빨래는 자동으로 비워지지 않아요.
- 실제 서비스에서는 주인 알림이 서버를 거쳐 주인 휴대폰으로 가야 해요. 프로토타입에서는 그 알림을 이 기기에 대신 띄워요.

## 앱 없이 웹으로 보기 (아직 켜지 않음)

세탁기 QR에는 웹 주소(`https://cheetahisdancing.github.io/indis-laundry/?r=dorm1&m=1-washer-1`)가 들어가요.
웹 페이지와 전송 코드는 있지만 `docs/config.js`의 데이터베이스 주소가 비어 있고 GitHub Pages도 꺼져 있어서, **지금 휴대폰 카메라로 찍으면 페이지가 열리지 않아요.** 앱의 'QR 스캔'으로 찍으면 앱 안에서 그 기기 화면이 열려요. 예전 `indis://` QR도 동작해요.

```
ESP32 ──BLE──▶ 세탁실 중계 휴대폰(인디스 앱) ──인터넷──▶ Firebase ◀── 웹 페이지(docs/)
```

- 센서와 연결된 휴대폰 한 대에서 **진동 센서 → 웹 현황 중계**를 켜 두면, 그 앱의 현황을 바뀔 때마다(최소 5초 간격), 바뀐 게 없어도 1분마다 올려요. 앱을 화면에 켜 둔 동안에만 올려요.
- 웹은 10초마다 읽고, 3분 넘게 소식이 없으면 경고를 띄워요.
- 센서가 없는 세탁기의 예시 데이터도 함께 올라가요. 실제로 공개하기 전에 빼야 해요.

### 웹 현황을 켜는 방법

1. [Firebase 콘솔](https://console.firebase.google.com)에서 프로젝트를 만들고(무료 Spark 요금제) **Realtime Database**를 만들어요.
   위치는 `asia-southeast1`(싱가포르)를 추천해요.
2. Realtime Database → **규칙** 탭에 `firebase/database.rules.json` 내용을 붙여 넣고 게시해요.
   (`/status`만 누구나 읽고 쓸 수 있어요. 수업 시연용이라 쓰기를 막지 않았어요.)
3. Realtime Database 맨 위의 주소(`https://...firebasedatabase.app`)를 복사해서
   - `docs/config.js`의 `dbUrl`에 넣고 커밋해요.
   - 중계 휴대폰 앱의 **진동 센서 → 웹 현황 중계** 칸에 넣고 스위치를 켜요.
4. GitHub 저장소 **Settings → Pages → Build and deployment**에서 Source를 `Deploy from a branch`,
   Branch를 `main` / `/docs`로 고르고 저장해요. 1~2분 뒤 `https://cheetahisdancing.github.io/indis-laundry/`가 열려요.
5. 앱에서 기기 상세 → **이 기기의 QR 코드 보기**로 새 QR을 띄워 인쇄해서 세탁기에 붙여요.

> 지금 규칙은 시연용이라 `/status`를 **누구나 고칠 수 있어요.** 실제 이용자에게 공개하기 전에 쓰기 권한을 꼭 제한하세요.

## 아직 안 되는 것

- **주인을 모릅니다.** 센서가 찾은 세탁물은 사람과 연결되지 않고, 주인 알림이 주인 휴대폰으로 가지 않아요. 바구니로 옮겼다는 알림도 설계만 했어요.
- **문이 열려도 빨래가 남아 있을 수 있어요.** 이때도 앱은 '사용 가능'으로 보여 줘요.
- **세탁기마다 판단 기준을 맞춰야 해요.** 평소 세탁 진동은 멈춘 상태보다 조금 큰 정도라, 시작 판단이 끝 판단보다 덜 확실해요.
- **센서 연결이 끊기면** 짧은 안내 뒤 남은 시간이 예상치로 계속 흘러요. 화면에서 실제 값과 구분되지 않아요.
- **마지막 탈수를 못 찾으면** 진동이 5분 멈출 때까지 남은 시간이 1분에 머물러요.
- **예시 데이터와 센서 데이터가 비슷하게 보여요.** 세탁기 카드에 구분 표시가 필요해요.
- **알림 권한을 끄면** 알림이 오지 않고, 그 이유도 알려 주지 않아요.
- 주인 알림은 1분 뒤 다시 보낼 수 있어요. 세탁물 한 번에 한 번으로 줄이는 것이 좋아요.
- 앱에는 생활관 1~10동과 여사 1~3동만 있고 RC 세탁실 구조는 없어요. 화면은 한국어만 있어요.
- 센서는 테이프로 붙인 시제품이에요. 케이스, 상시 전원, 관리 부서 승인이 필요해요.
