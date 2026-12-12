// 인디스 세탁기 센서 (ESP32 DevKitC)
// - ADXL335 가속도(진동) 3축을 100Hz로 읽어서 블루투스(BLE)로 휴대폰 앱에 실시간 전송
// - 문 자석 센서(리드 스위치)로 문 열림/닫힘 전송
// - 앱(인디스 → 진동 센서 화면)이 이 값을 받아 세탁/헹굼/탈수/종료를 분석하고 기록함
//
// 배선: ADXL335 X->34, Y->35, Z->32, VCC->3V3, GND->GND
//       문 센서 한쪽 선->27, 다른 쪽 선->GND
// 보드: "ESP32 Dev Module" (Arduino IDE, esp32 보드 패키지 2.x / 3.x 모두 가능)
// 시리얼 모니터 속도: 115200 (0.2초마다 값 출력, 확인용)
//
// BLE 패킷 (알림 1번 = 64바이트):
//   [0] 0xA5  [1] 순번(0~255)  [2] 문(1=열림, 0=닫힘)  [3] 샘플 수 N(=10)
//   [4..] N개 × (X, Y, Z) 각각 uint16 밀리볼트, 리틀엔디언

#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>

const int PIN_X = 34;
const int PIN_Y = 35;
const int PIN_Z = 32;
const int PIN_DOOR = 27;

// Nordic UART 서비스 UUID (앱과 같아야 함)
#define SERVICE_UUID "6E400001-B5A3-F393-E0A9-E50E24DCCA9E"
#define TX_UUID      "6E400003-B5A3-F393-E0A9-E50E24DCCA9E"

const uint32_t SAMPLE_US = 10000;   // 10ms = 100Hz
const int BATCH = 10;               // 10개 모아서 한 번에 전송 (초당 10번)

BLECharacteristic* txChar = nullptr;
volatile bool connected = false;
uint8_t packet[4 + BATCH * 6];
int batchCount = 0;
uint8_t seq = 0;

class ServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer* server) override {
    connected = true;
    Serial.println("앱 연결됨");
  }
  void onDisconnect(BLEServer* server) override {
    connected = false;
    Serial.println("앱 연결 끊김 → 다시 광고 시작");
    delay(100);
    BLEDevice::startAdvertising();
  }
};

// 잡음을 줄이려고 4번 읽어서 평균
int readMv(int pin) {
  long sum = 0;
  for (int i = 0; i < 4; i++) sum += analogReadMilliVolts(pin);
  return (int)(sum / 4);
}

void putU16(int index, int value) {
  if (value < 0) value = 0;
  if (value > 65535) value = 65535;
  packet[index] = value & 0xFF;
  packet[index + 1] = (value >> 8) & 0xFF;
}

void setup() {
  Serial.begin(115200);
  delay(500);
  analogSetAttenuation(ADC_11db);   // 0~약 3.1V까지 읽기
  pinMode(PIN_DOOR, INPUT_PULLUP);  // 자석 붙음=LOW(닫힘), 떨어짐=HIGH(열림)

  BLEDevice::init("INDIS");         // 앱이 이 이름으로 찾음 (짧아야 광고에 다 들어감)
  BLEDevice::setMTU(185);
  BLEServer* server = BLEDevice::createServer();
  server->setCallbacks(new ServerCallbacks());
  BLEService* service = server->createService(SERVICE_UUID);
  txChar = service->createCharacteristic(TX_UUID, BLECharacteristic::PROPERTY_NOTIFY);
  txChar->addDescriptor(new BLE2902());
  service->start();

  BLEAdvertising* adv = BLEDevice::getAdvertising();
  adv->addServiceUUID(SERVICE_UUID);
  adv->setScanResponse(true);
  BLEDevice::startAdvertising();

  Serial.println("센서 시작 - 앱에서 '센서 연결'을 누르세요");
}

void loop() {
  static uint32_t next = micros();
  static uint32_t lastPrint = 0;
  if ((int32_t)(micros() - next) < 0) return;
  next += SAMPLE_US;

  int x = readMv(PIN_X);
  int y = readMv(PIN_Y);
  int z = readMv(PIN_Z);
  bool open = digitalRead(PIN_DOOR) == HIGH;

  int base = 4 + batchCount * 6;
  putU16(base, x);
  putU16(base + 2, y);
  putU16(base + 4, z);
  batchCount++;

  if (batchCount == BATCH) {
    packet[0] = 0xA5;
    packet[1] = seq++;
    packet[2] = open ? 1 : 0;
    packet[3] = BATCH;
    if (connected) {
      txChar->setValue(packet, sizeof(packet));
      txChar->notify();
    }
    batchCount = 0;
  }

  if (millis() - lastPrint >= 200) {
    lastPrint = millis();
    Serial.printf("X=%4d mV  Y=%4d mV  Z=%4d mV  | 문: %s | 앱: %s\n",
                  x, y, z, open ? "열림" : "닫힘", connected ? "연결됨" : "대기");
  }
}
