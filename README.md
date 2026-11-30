# 길트임 로거 — 센서 수집·라벨링 + S25 Ultra 진단 (연구용)

순수 Java · XML Views + Material 3(다이내믹 컬러) · Room 2.8.5(`annotationProcessor`) · minSdk 31 / target 36 / compileSdk 37.
명세: `LOGGER_SPEC.md`(Round 3 통합본). 이 앱은 연구용 수집기이며 감지 모델·지오펜스는 범위 밖이다.

## 빌드
```bash
brew install openjdk@21            # JDK 가 없을 때 (sudo 불필요)
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties   # 커밋하지 않음(.gitignore)
./gradlew test assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```
필요 SDK: platform `android-37.0`, build-tools 36.0.0 이상.

## 설치 / 실행 (S25 Ultra)
1. 폰: 설정 > 개발자 옵션 > USB 디버깅 ON, USB 연결 후 허용.
2. `~/Library/Android/sdk/platform-tools/adb devices` 에 기기가 `device` 로 보이는지 확인.
3. `~/Library/Android/sdk/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk`
4. 앱 실행 → 권한 허용(위치 정밀+대략, 알림). **설정 화면**에서 배터리 '제한 없음' / 절전 예외 앱 지정.

## 화면
| 화면 | 내용 |
|---|---|
| 홈 | 건물 선택(사전 등록·수정), 시작 층/로비, 휴대 방식(hand_view/hand_swing/pocket/bag), 세션 시작 |
| 수집 중 | 경과·행 수·공백 수, 종류 선택(엘리베이터/에스컬레이터/계단/대기/통과/일반) + 큰 [시작]/[끝], 세션 종료 |
| 세션 | 목록·체크 → ZIP 만들기(저장 SAF / 공유 / `adb pull`), 탭 → 타임라인 편집기, 길게 누르면 삭제 |
| 편집기 | 기압·가속도 크기 그래프(핀치 줌·드래그), 이벤트 띠 탭 선택, 경계 ±0.1/±1.0 s, 층·로비·방향·휴대·불확실도, 음성 동기 환산, 저장=revision 추가 |
| 진단 | ① 스냅샷 ② 60초 실효 Hz ③ 화면 꺼짐 N분 ④ Wi-Fi 0·31·62·93·124초 실측 → JSON/요약 CSV ZIP |
| 설정 | maxReportLatency(0 / 1 s), WakeLock, 동기음, One UI 직접 입력, 배터리 안내 카드·설정 인텐트 |

## 한 번의 수집 흐름 (D3 인수 시나리오)
1. 홈에서 건물을 등록하고 세션 시작 → 화면 잠금(주머니). 시작 약 2.5초 뒤 동기음, 종료 시 종료 동기음이 울린다.
2. (주머니 모드) 폰 기본 녹음기나 다른 기기로 '승차/하차'를 말해 둔다 — 앱은 마이크를 열지 않는다.
3. 앱에서 세션 종료 → 세션 목록 → 편집기에서 이벤트 경계·층·로비·방향 입력 / 음성 동기 입력(녹음상 동기음·발화 시각).
4. 세션 목록에서 체크 → ZIP 만들기 → `adb pull` 또는 SAF 저장.
5. PC: `python3 tools/validate_session.py gilteuim_xxxx.zip` → `결과: PASS`.

## 세션 폴더 (ZIP 안: `<session_id>/…`)
`session.json`, `sensors.csv`, `wifi.csv`, `scans.csv`, `events.csv` — 형식은 명세 2장 그대로.
- 측정 시각 = `SensorEvent.timestamp`(ns, 부팅 기준), 수신 시각 = `elapsedRealtimeNanos()`; 벽시계는 표시용.
- `ap_id` = HMAC-SHA256(설치별 비밀키, BSSID) 앞 24 hex. 키는 앱 내부에만 있고 내보내지 않는다(앱 삭제 시 키 초기화).
- `events.csv` 는 **전체 revision 이력**(수정 시 원본 보존, revision+1 행 추가). 같은 `event_id` 중 revision 최대가 현재 값.
  삭제는 `kind=deleted` 표식 revision. **라벨 입력(버튼/음성) 시각은 분석 특징에서 제외**해야 한다.
- 비정상 종료 세션은 다음 앱 실행 시 `aborted` 로 표시되며 완성된 행은 보존된다.

## 검증기
```bash
python3 tools/validate_session.py session.zip [session2.zip | 세션폴더 ...] [--json report.json]
```
행 수, 센서별 실효 Hz·간격 중앙값/p95/최대 공백·0.5 s 초과 공백, t_event 단조성, 이벤트 범위·revision 연속성,
Wi-Fi 관측 나이 분포(5 s 초과 비율), ap_id 가 원 BSSID 형식이 아닌지, 능동 요청 120 s 내 ≤4회를 검사한다. 오류 시 종료 코드 1.
샘플: `./gradlew test` 가 실제 writer 로 `app/build/sample/sample_session.zip` 을 만든다 →
`python3 tools/validate_session.py app/build/sample/sample_session.zip`.

## Wi-Fi 스캔 정책
수동 `SCAN_RESULTS_AVAILABLE_ACTION` 수신은 세션 내내. 능동 `startScan()` 은 토큰 버킷(**120 s 내 4회 이하**, 소비 토큰이 정확히 120 s 후 반환,
세션·진단 간에 상태 유지) + 기본 35 s 주기 + [시작] 마킹 시 마지막 관측이 30 s 이상 지났으면 1회. **앱이 전경일 때만** 능동 요청(배경 0회).
실패·빈 결과·버킷 거절·타임아웃도 `scans.csv` 에 기록. 분석 시 관측 나이 `t_event − t_seen_us×1000` > 5 s 는 결측 처리(앱은 원자료만 저장).

## 진단 절차 (D4, 사용자 수행)
진단 화면에서 순서대로:
1. **①** 스냅샷 저장 — 모델·빌드·SDK·One UI·targetSdk·권한·절전 예외·센서 속성(wake-up 변형 포함)·RTT.
2. **②** 60초 실효 Hz: 배칭 0 / 1s 각 1회 (화면 켠 채).
3. **③** 화면 꺼짐 15분: (배칭 0|1s) × (WakeLock ON|OFF) 4조합을 각각 시작 → **화면 끄기** → 15분 뒤 켬. 충전기는 뽑을 것(충전 중이면 결과에 표시됨).
   배터리 기준선: '센서 수집 OFF' 로 같은 시간(30분 권장) 한 번, 수집 ON 으로 한 번. %p 차이가 0 이면 해상도 미달로 해석.
4. **④** Wi-Fi: 화면을 켜 둔 채 약 2분 20초. 능동 요청 성공/갱신/관측 나이와 수동 수신 횟수 기록.
5. **결과 ZIP 내보내기** → `adb pull` 또는 저장/공유. (`diagnostics_summary.csv` 포함)

## 구조
```
app/src/main/java/com/gilteuim/logger/
  core/     TokenBucket, Csv, TimeConv, StreamStats, ApIdHasher, EventRevisions, OneUiVersion (Android 비의존, JUnit)
  data/     Room: Building/Floor/Lobby 사전, Session, Event(+revision)
  collect/  CollectionService(FGS location), SensorRecorder(HandlerThread), WifiScanner, SyncBeep, SessionFiles, ZipExporter, DeviceInfo
  diag/     DiagnosticService, DiagInfo, DiagState
  ui/       Home/Collect/Sessions/Editor/Diagnostics/Settings, TimelineView
tools/validate_session.py
```

## 알려진 한계 / 결정 사항
- FGS(location)는 위치(정밀) 권한이 있어야 시작 가능(Android 14+). 권한 거절 시 **FGS 없이** 화면 켠 축소 모드(IMU+기압만, Wi-Fi 없음)로 동작.
- `NEARBY_WIFI_DEVICES` 는 manifest 에 `neverForLocation` 없이 선언만 하고 런타임 요청은 하지 않는다(정밀 위치 권한으로 스캔 결과 접근 충분).
- 동기음 시각은 `AudioTrack.play()` 직전 elapsed 값이며 오디오 출력 지연(수십 ms)은 포함되지 않는다 → 편집기 불확실도 기본값에 반영.
- 화면 꺼짐 진단은 종료 판정을 센서 콜백·정확하지 않은 알람 두 경로로 한다(WakeLock OFF 에서 CPU 정지 시에도 종료되도록). 실제 길이는 `elapsed_sec` 로 기록.
- 이어버드(MediaSession) 마킹은 미구현(명세상 선택).
