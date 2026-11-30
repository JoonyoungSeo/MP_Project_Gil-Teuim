# 길트임 수집·라벨링 앱 + S25 Ultra 진단 — 구현 명세 (Round 3 합의 통합본)

근거: 3자 토론 라운드 3 메모
- Codex: /Users/joonyoung/.ao/data/artifacts/mp_project_gil-teuim-2/memo_round3.md
- Gemini: /Users/joonyoung/.ao/data/artifacts/mp_project_gil-teuim-3/memo_round3.md
두 메모를 반드시 읽고, 아래 통합 결정과 충돌하면 **아래 결정이 우선**한다.

## 0. 확정 조건
- 마감: 2026-12-14 (KST). 오늘 12/1 = D1. **D3(12/3) 끝까지 MVP를 S25 Ultra에 설치 가능한 상태**로 만드는 것이 최우선 목표. D4부터 사용자가 실기 진단·현장 수집을 시작한다.
- 1인, Galaxy S25 Ultra(국내형 SM-S938N, Android 16 또는 17 / One UI 8.5 또는 9 — 실기기에서 확인) 1대.
- 기존 건물 Wi-Fi AP '수신'은 허용(신규 장치 설치 금지).
- **순수 Java** (앱 소스에 Kotlin 금지; Gradle 빌드 스크립트는 Kotlin DSL이든 Groovy든 무방), **XML Views + Material Components for Android (Theme.Material3.*)**, **Room 2.x + Java annotationProcessor** (Room 3 / KSP 금지). 라이브러리 버전은 Java annotationProcessor를 지원하는 최신 안정판으로 고정.
- 이 앱은 연구용 수집기다. 감지 모델·지오펜스·확인 알림은 2주차 선택 범위이며 이번 작업 범위가 아니다(구조만 확장 가능하게).

## 1. 센서·시계 (두 주 가설 모두를 지원하도록 GRV 포함)
| 센서 | 요청 주기 |
|---|---|
| TYPE_ACCELEROMETER | 100 Hz (10,000 µs) |
| TYPE_GYROSCOPE | 100 Hz |
| TYPE_MAGNETIC_FIELD | 100 Hz |
| TYPE_GAME_ROTATION_VECTOR | 100 Hz (중력 정렬 가설용) |
| TYPE_PRESSURE | 10 Hz (100,000 µs) |
- 모두 200 Hz 이하이므로 HIGH_SAMPLING_RATE_SENSORS 불필요.
- `maxReportLatencyUs`는 설정값(기본 0, 대안 1,000,000). 수집 세션 기본값은 D4 진단 결과로 정하므로 **설정 화면에서 바꿀 수 있어야 함**.
- 전용 HandlerThread에서 리스너 수신 → 값 복사 → 버퍼 → BufferedWriter로 1~2초마다 flush.
- 측정 시각 = `SensorEvent.timestamp`(ns, 부팅 기준 단조), 수신 시각 = `SystemClock.elapsedRealtimeNanos()`. 세션 시작 시 (currentTimeMillis, elapsedRealtimeNanos) 쌍 저장. 벽시계는 표시용.

## 2. 파일 포맷 (세션 폴더 단위, UTF-8)
- `session.json`: schema_version, session_id(UUID), building_id, start_floor, start_lobby, carry(hand_view/hand_swing/pocket/bag), KST 시작 시각, start_wall_ms, start_elapsed_ns, end_elapsed_ns, 기종, Build.FINGERPRINT, SDK_INT, One UI 버전(가능하면 `ro.build.version.oneui` 등 조회, 실패 시 사용자가 입력), 앱 버전, 센서별 요청 주기·maxReportLatency·실제 vendor/name/minDelay/fifo, wake lock 사용 여부, 권한 상태, 종료 상태(completed/aborted).
- `sensors.csv`: `type,t_event_ns,t_recv_ns,v0,v1,v2,v3,accuracy` (type ∈ ACC/GYR/MAG/GRV/PRS; 기압은 v0만, GRV는 v0~v3 쿼터니언 성분 + 필요 시 v4 대신 별도 열 없이 v3까지).
- `wifi.csv`: `scan_id,t_recv_ns,t_seen_us,ap_id,rssi_dbm,freq_mhz,is_80211mc` — `ap_id`는 설치별 고정 비밀키로 BSSID를 HMAC-SHA256 처리한 값(날짜 간 대조 가능, 원 BSSID는 내보내지 않음). `t_seen_us`는 `ScanResult.timestamp`(부팅 후 µs).
- `scans.csv`: `scan_id,t_request_ns,t_recv_ns,source(active/passive),updated(bool),status` — 실패·빈 결과·쓰로틀링 거절도 기록.
- `events.csv`: `event_id,t_start_ns,t_end_ns,kind,from_floor,to_floor,from_lobby,to_lobby,carry,direction,source,uncertainty_ms,revision`
  - kind ∈ elevator / escalator / stairs / wait(승강장 대기 후 미탑승) / pass(승강장 통과) / ordinary(일반 비탑승)
  - source ∈ button / sync_audio_edit / edit. 수정 시 원본을 지우지 않고 revision 증가 행 추가.
- Room: Session, Event(+revision 이력), Building/Floor/Lobby 사전(사용자가 등록) 엔티티. 고속 원자료는 Room에 넣지 않고 파일 경로·행 수·결측 통계만 저장.

## 3. 라벨링 UX (라벨 동작이 센서 단서로 새지 않게)
- **MVP**: (a) 손 휴대용 큰 버튼 [시작]/[끝] + 종류 선택(엘리베이터/에스컬레이터/계단/대기/통과/일반). 비탑승(wait/pass/ordinary)도 **같은 버튼 동작**으로 마킹. (b) **사후 타임라인 편집기**: 세션 종료 후 기압·가속도 크기 그래프 위에서 이벤트 경계를 ±0.1 s 단위로 조정, 층·로비·방향 입력.
- **주머니 모드 (MVP 포함)**: Codex안 채택 — 세션 시작·종료 시 앱이 **동기음(비프)**을 내고 그 시각(elapsed ns)을 기록. 사용자는 폰 기본 녹음기 또는 다른 기기로 '승차/하차'를 말해 둔다. 편집기에서 녹음상의 동기음과 발화 시각을 입력하면 이벤트 시각으로 환산. 앱은 마이크 권한을 요구하지 않는다. 동기음은 분석 구간 밖(세션 시작 직후/종료 직전)에 둔다.
- (선택, 시간 남으면) MediaSession으로 블루투스 이어버드 버튼 마킹 — 진단에서 화면 꺼짐 동작 확인 후에만.
- 라벨 입력 시각은 분석 특징에서 제외됨을 문서화.

## 4. Wi-Fi 스캔 정책
- 세션 중 `SCAN_RESULTS_AVAILABLE_ACTION` 수동 수신 항상.
- 능동 `startScan()`: **토큰 버킷으로 최근 120초 내 4회 이하 보장**. 기본 35초 주기 + 이벤트 [시작] 마킹 시 마지막 관측이 30초 이상 지났으면 1회 요청(버킷 허용 시). 배경 상태 능동 요청 0회.
- 관측 나이 = t_event − t_seen_us×1000. 분석 시 5초 초과는 결측(앱은 원자료만 저장).
- 권한: ACCESS_FINE_LOCATION(+COARSE 동시 요청), ACCESS_WIFI_STATE, CHANGE_WIFI_STATE, 위치 설정 ON 확인. target 33+면 NEARBY_WIFI_DEVICES 요구 사항 확인(위치 유도 목적이므로 neverForLocation 선언 금지).
- 공식 근거: https://developer.android.com/develop/connectivity/wifi/wifi-scan , https://developer.android.com/reference/android/net/wifi/ScanResult

## 5. 화면 꺼짐/주머니에서 끊기지 않기
- 보이는 Activity에서 시작하는 `foregroundServiceType="location"` FGS, `startForegroundService` 후 즉시 `ServiceCompat.startForeground()`, 지속 알림(경과 시간·센서 행 수·종료 액션).
- 권한: FOREGROUND_SERVICE, FOREGROUND_SERVICE_LOCATION, POST_NOTIFICATIONS(거절돼도 FGS 동작), 위치 while-in-use. 수동 시작이므로 ACCESS_BACKGROUND_LOCATION 불필요.
- 활성 세션 동안만 PARTIAL_WAKE_LOCK(설정 토글, 기본 ON, 120분 타임아웃, onDestroy 해제).
- 위치 권한 거절 시: Wi-Fi 없이 IMU+기압만 수집하는 축소 모드(화면 켠 상태 권장 안내).
- 설정 화면에 One UI 배터리 '제한 없음' / '절전 예외 앱' 안내 카드와 해당 설정으로 가는 인텐트.
- 근거: https://developer.android.com/develop/background-work/services/fgs/service-types , https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start , https://source.android.com/docs/core/interaction/sensors/batching

## 6. 내보내기
- 종료 시 버퍼 flush·파일 close 후 Room에 완료 표시. 비정상 종료 세션은 aborted로 표시하고 완성된 행은 보존.
- 세션(또는 선택한 여러 세션) → ZIP을 `getExternalFilesDir("exports")`에 생성(adb pull 가능) + `ACTION_CREATE_DOCUMENT`(SAF)로 사용자 위치에 저장 + 공유 시트.
- 저장소에 `tools/validate_session.py`(Python 3, 표준 라이브러리 + 선택적으로 pandas) 작성: ZIP을 풀어 행 수, 센서별 실효 Hz·간격 중앙값/p95/최대 공백, 시각 단조성, 이벤트 범위 유효성, Wi-Fi 관측 나이 분포를 출력. README에 사용법.

## 7. S25 Ultra 실기기 진단 (앱 내 '진단' 화면 + 결과 JSON/CSV 내보내기)
- [ ] 모델·빌드·SDK·One UI·targetSdk·권한 상태·배터리 최적화 상태.
- [ ] 5개 센서: 존재 여부, vendor/name, minDelay/maxDelay, fifoMaxEventCount, fifoReservedEventCount, isWakeUpSensor, wake-up 변형 존재 여부.
- [ ] 60초 실효 Hz = (n−1)/경과초, 간격 중앙값·p95·최대, 수신 지연(t_recv − t_event) 분포.
- [ ] 화면 꺼짐 N분(기본 15) 테스트: maxReportLatency 0 vs 1s × WakeLock ON/OFF — 0.5초 초과 공백 수·최대 공백·배터리 %p 변화.
- [ ] Wi-Fi: FEATURE_WIFI_RTT, WifiRttManager.isAvailable(), 스캔 결과 중 is80211mcResponder 수. 전경에서 0·31·62·93·124초 능동 요청의 성공/갱신/관측 나이 실측.
- [ ] 배터리 30분 대기 vs 수집 비교(해상도 부족하면 그렇게 표시).

## 8. MVP 인수 기준 (D3까지)
1. 디버그 APK 빌드 성공, (기기 연결 시) S25 Ultra 설치·실행.
2. 시작 → 화면 잠금 상태 수집 → 종료 → 이벤트 마킹·편집 → ZIP 내보내기 → PC에서 `validate_session.py` 통과, 1회 흐름이 동작.
3. 진단 화면 1회 실행 결과가 내보내짐.
4. Material 3 테마(다이내믹 컬러 포함)로 화면 3~4개: 홈(건물 선택/세션 시작), 수집 중, 세션 목록·편집기, 진단/설정.
있으면 좋은 것(D4 이후): 이어버드 마킹, 건물/로비 사전 UI 개선, 그래프 개선.
