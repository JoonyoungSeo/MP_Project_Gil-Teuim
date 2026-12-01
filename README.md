# 길트임 로거 — 센서 수집·라벨링 + S25 Ultra 진단 (연구용)

> ## ⚠️ 앱이 두 개다 — 현장 수집 기간에는 기존 `com.gilteuim.logger`('길트임 로거')를 계속 쓴다
> `main` 의 `app/build.gradle` 은 **debug 빌드에만 `applicationIdSuffix ".detect"`** 를 붙인다. 그래서 `main` 에서 `assembleDebug` 한 APK 는
> **`길트임 감지(개발)` / `com.gilteuim.logger.detect`** 로 설치되고, 폰에 이미 있는 현장 수집 앱을 덮어쓰지 않고 **나란히** 설치된다(앱 서랍에 앱 2개).
>
> | | 현장 수집용 (기존) | `main` 디버그 빌드 (개발용) |
> |---|---|---|
> | 패키지(applicationId) | `com.gilteuim.logger` | `com.gilteuim.logger.detect` |
> | 앱 이름 | 길트임 로거 | 길트임 감지(개발) |
> | 빌드 | PR #2 시점 빌드(접미사 없음 — PR #2 머지 커밋 `9a14d1a` 에는 `.detect` 가 없다) | `main` 에서 `assembleDebug` |
> | 세션·ZIP·진단 저장 위치 | `/sdcard/Android/data/com.gilteuim.logger/files/{sessions,exports,diagnostics}/` | `/sdcard/Android/data/com.gilteuim.logger.detect/files/{sessions,exports,diagnostics}/` |
> | 데이터 | Room DB·세션 파일·알림 채널이 **서로 공유되지 않음** (한쪽을 지워도 다른 쪽은 그대로) | 〃 |
>
> - **현장 수집에는 기존 `com.gilteuim.logger` 만 쓴다.** `main` 의 개발용 앱으로 수집하면 데이터가 두 앱에 갈라지고, 개발용 앱의 감지 세션은 `split_role=dev` 로 저장된다.
> - `main` 의 APK 를 `adb install -r` 해도 현장 수집 앱은 **업데이트되지 않는다**(패키지가 다르다). 현장 수집 앱을 바꿔야 하면 PR #2 시점 소스에서 따로 빌드해 `com.gilteuim.logger` 로 설치해야 한다.
> - 파일 위치는 앱마다 다르다. 예) 현장 수집 앱의 ZIP: `adb pull /sdcard/Android/data/com.gilteuim.logger/files/exports/<zip 이름>`, 개발용 앱: `…/com.gilteuim.logger.detect/files/exports/<zip 이름>`. 앱이 보여 주는 경로(ZIP 만들기 대화상자)를 그대로 쓰면 된다.
> - 어느 앱인지 헷갈리면: `adb shell pm list packages | grep gilteuim` → `com.gilteuim.logger`(현장 수집) / `com.gilteuim.logger.detect`(개발용).

## ✅ 현장 수집 체크리스트 (첫 수집 전에 위에서부터)

### 0. 개발 테스트 데이터 삭제 — 연구 데이터와 섞이지 않게
폰에 개발자 동작 검증용 세션 **9개**가 남아 있다(모두 집에서 만든 테스트, 연구 데이터 아님). 실제 수집 **전에** 전부 지운다.
1. 앱 → **세션** 화면. 삭제는 행을 **길게 누름** → 확인 후 지운다. (수집 중인 세션은 삭제할 수 없다.)
   - **`main` 이후 빌드**(개발용 앱 포함)는 각 행 둘째 줄에 `ID xxxxxxxx`(세션 ID 앞 8자리)가 보이고 확인 창 제목이 `세션 xxxxxxxx… 삭제` 이므로 아래 표의 **ID(앞 8자리)** 가 일치하는 행만 삭제한다(일치하지 않으면 그대로 둔다).
   - **PR #2 시점 현장 수집 빌드(`com.gilteuim.logger`)에는 ID 표시가 없다**(PR #4 에서 추가). 시작 시각·건물 이름만으로는 같은 건물(`개발 테스트(집)`)의 다른 세션과 구분할 수 없으므로, 이 앱에서는 **행마다 ZIP ID 대조를 통과한 것만 삭제**한다:
     1. 지우려는 행 **하나만** 체크 → **ZIP 만들기** → 대화상자(또는 `exports/`)의 파일명 `gilteuim_<8자리>_<시각>.zip` 의 **`gilteuim_` 바로 뒤 8자리**를 읽는다.
     2. 그 8자리가 아래 표의 세션 ID 앞 8자리와 **일치하면** 그 행만 삭제한다. **일치하지 않거나 표에 없으면 삭제하지 않고 그대로 둔다**(다른 수집 데이터일 수 있다).
     3. 삭제한 세션은 아래 표의 확인 칸에 ☑ 표시한다(앱 목록이 아니라 이 표가 진행 기록이다).
2. 지울 세션 (앞 8자리로 구분, 건물 이름 '개발 테스트(집) — 연구 데이터 아님' 또는 'TestA'):

| 세션 ID | 건물 | 종료 상태 | ZIP 대조 후 삭제 |
|---|---|---|---|
| `64f2d5e0-2f6b-4d20-8537-286053ad2b95` | TestA | aborted | ☐ |
| `94f19707-8e7d-4159-836f-eccc820f295e` | dev_home | completed | ☐ |
| `44424704-9f0f-4744-be23-e490364b073b` | dev_home | completed | ☐ |
| `13673965-b66a-435b-821d-0903db447337` | dev_home | completed | ☐ |
| `c362c08d-145c-4ada-9ee2-472f864a091f` | dev_home | completed | ☐ |
| `20b760f2-93c4-4251-8a1b-18ae0c150f52` | dev_home | aborted (강제 종료 복구 시험) | ☐ |
| `25bd3223-5c91-42c5-a6cc-06c9f2157352` | dev_home | completed | ☐ |
| `086078c1-4f67-4bec-ab6c-318258168d35` | dev_home | aborted (강제 종료 복구 시험) | ☐ |
| `79f459e8-ad49-4aa7-b442-213d76f3babd` | dev_home | aborted (session.json 삭제 복구 시험) | ☐ |

3. **완료 기준은 '아래 표의 9개 세션이 모두 ☑(ZIP 대조 후 삭제 완료)'** 이다. ID 가 보이지 않는 앱(PR #2 시점 빌드)에서는 **'목록이 비었다'가 아니라 표의 ☑ 로 판단**하며, 표에 없는 세션(이미 만든 실제 수집 등)은 **ID 대조를 통과하지 못하는 한 그대로 둔다**. ID 가 보이는 빌드(`main` 이후)에서는 목록에서 표의 ID 9개가 사라졌는지로도 확인할 수 있다. 진단 결과 JSON(`diag_*.json`, 앱 전용 외부 저장소 `/sdcard/Android/data/<패키지>/files/diagnostics/`)은 개발용 측정이므로 보존해도 되지만 연구 세션과 별개다.
4. 건물 사전의 'TestA' 는 쓰지 않는다(필요하면 홈 → '건물 등록/수정'). 개발·시험용 세션은 앞으로도 **`dev_home` / `split_role=dev`** 로만 만든다.

### 1. 설치·권한·절전 (한 번만)
- [ ] `adb devices -l` 에 폰이 `device` 로 보임. **현장 수집 앱(`길트임 로거`, `com.gilteuim.logger`)은 새로 설치하지 않고 기존 것을 쓴다.** (`main` 의 개발용 APK 를 따로 시험 설치할 때만: `adb install -r app/build/outputs/apk/debug/app-debug.apk` → `Success`, 앱 서랍에 **`길트임 감지(개발)`** 이 나란히 생긴다.)
- [ ] 위치 권한 **정확한 위치 + 대략적 위치 모두 '앱 사용 중에만 허용'**, 알림 허용, 폰 위치(GPS) 설정 ON.
- [ ] 설정 화면 → 배터리 **'제한 없음'**(앱 정보) + 배터리 최적화 예외 → 카드의 '현재 절전 예외' 가 **예(제한 없음)**.
- [ ] 설정 화면의 배칭 지연·WakeLock·동기음 값 확인(수집 기본값은 아래 화면 꺼짐 진단 결과로 정한다).

### 2. 화면 꺼짐 진단 — 사용자가 직접 (보안 잠금 때문에 자동화 불가)
목적: 주머니(화면 꺼짐)에서 센서가 끊기지 않는 설정을 찾는다. **충전기를 뽑고**, 한 조합이 끝날 때마다 폰을 깨워 잠금을 풀고 다음 조합을 시작한다.
1. 앱 → **진단** → '화면 꺼짐 테스트 시간(분)' = **15**, '센서 수집 ON' 켬.
2. **우선순위: ① 배칭 0 + WakeLock ON(표 #1)을 가장 먼저** 실행한다(기본값 후보). 시간이 남으면 나머지 3조합을 같은 방식으로 비교한다. 각 조합: 옵션 설정 → **③ 화면 꺼짐 테스트** 버튼 → **전원 버튼으로 화면 끄기** → 15분 대기 → 화면 켜고 잠금 해제(자동으로 종료·저장됨).

| # | 배칭 | WakeLock | 상태 |
|---|---|---|---|
| 1 | 0 | ON | ☐ **(우선·기본값 후보)** |
| 2 | 0 | OFF | ☐ (집에서 10분 시험: 충전 중 공백 0건 — 충전기 분리 상태로 재측정 필요) |
| 3 | 1s | ON | ☐ |
| 4 | 1s | OFF | ☐ |

3. 결과 판정(진단 화면의 '최근 결과' 또는 내보낸 `diagnostics_summary.csv`), **센서 5종 각각**:
   - `gaps>0.5s`(= `gaps_over_500ms_incl_edges`) **0**, `커버리지`(= `coverage_pct`) **≈100%**, `꼬리`(= `tail_gap_ms`) 작음, `[샘플 없음]` 표시 없음 → **통과**.
   - 공백·꼬리 공백이 있거나 커버리지가 낮으면 → 그 조합은 **불합격**(화면 꺼짐에서 샘플 손실). **배칭 0 + WakeLock ON(#1)이 통과하면 그것을 기본값으로 채택**하고, 불합격일 때만 나머지 조합을 비교한다.
   - `화면꺼짐` 초 값이 테스트 길이에 가까운지 확인(꺼진 시간이 짧으면 무효).
4. **배터리 비교(선택)**: 충전기 분리 후 **30분** 동안 '센서 수집 OFF' 1회, '센서 수집 ON' 1회. %p 차이가 **0 이면 해상도 미달**로 기록(차이 없음으로 단정하지 않는다).
5. **결과 ZIP 내보내기** 버튼 → `adb pull`(다이얼로그의 명령) → 결과(합격 조합·공백 수)를 수집 기본 설정으로 반영: 합격한 조합 중 설정 화면에서 **배칭 지연**과 **WakeLock** 을 선택.

### 3. 현장 수집 직전 (세션마다)
- [ ] 홈: 건물(`inha_60th` / `inha_univ_stn` / `ganseok_stn`), 시작 층/로비, 휴대 방식, **split_role**(기본 train / 간석역 test_external — 바꿨다면 칩으로 확인) 확인.
- [ ] 손 휴대: 승강장(로비)에 **도착하는 즉시 [로비 도착]**(스캔 결과는 약 6초 뒤 도착) → 탑승·비탑승(wait/pass) 모두 같은 방식. 이후 [시작]/[끝].
- [ ] 주머니: 폰 기본 녹음기로 '승차/하차' 음성 + 시작 직후/종료 직전 동기음이 녹음에 들리게 한다(앱은 마이크를 쓰지 않음).
- [ ] 종료 후 '세션 종료' → 세션 화면에서 `completed` 확인(`aborted` 면 알림/대화상자 내용 확인).

### 4. 수집 후
- [ ] 세션 화면에서 이벤트 경계·층·로비·방향 입력(주머니는 '음성 동기 입력').
- [ ] 세션 체크 → **ZIP 만들기** → `adb pull` → `python3 tools/validate_session.py <zip>` → `결과: PASS`. WARN/ERROR 는 줄 그대로 기록.

---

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
   → `main` 의 debug 빌드는 **`길트임 감지(개발)` / `com.gilteuim.logger.detect`** 로 설치된다. 현장 수집 앱(`com.gilteuim.logger`)을 덮어쓰지 않으며(위 '앱이 두 개다' 참고), 현장 수집 기간에는 설치만 해 두고 수집에는 기존 앱을 쓴다.
4. 앱 실행 → 권한 허용(위치 정밀+대략, 알림). **설정 화면**에서 배터리 '제한 없음' / 절전 예외 앱 지정.

## 화면
| 화면 | 내용 |
|---|---|
| 홈 | 건물 선택(기본 프리셋 3개 + 사용자 추가), 시작 층/로비, 휴대 방식(hand_view/hand_swing/pocket/bag), 데이터 분할 split_role(train/val/test_internal/test_external), 세션 시작 |
| 수집 중 | 경과·행 수·공백 수, **[로비 도착] 버튼(Wi-Fi 스캔 요청 전용)**, 종류 선택(엘리베이터/에스컬레이터/무빙워크/계단/대기/통과/일반) + 큰 [시작]/[끝], 세션 종료 |
| 세션 | 목록·체크 → ZIP 만들기(저장 SAF / 공유 / `adb pull`), 탭 → 타임라인 편집기, 길게 누르면 삭제 |
| 편집기 | 기압·가속도 크기 그래프(핀치 줌·드래그), 이벤트 띠 탭 선택, 경계 ±0.1/±1.0 s, 층·로비·방향·휴대·불확실도, 음성 동기 환산, 저장=revision 추가 |
| 진단 | ① 스냅샷 ② 60초 실효 Hz ③ 화면 꺼짐 N분 ④ Wi-Fi 0·31·62·93·124초 실측 → JSON/요약 CSV ZIP |
| 설정 | maxReportLatency(0 / 1 s), WakeLock, 동기음, One UI 직접 입력, 배터리 안내 카드·설정 인텐트 |

## 한 번의 수집 흐름 (D3 인수 시나리오)
1. 홈에서 건물을 등록하고 세션 시작 → 화면 잠금(주머니). 시작 약 2.5초 뒤 동기음, 종료 시 종료 동기음이 울린다.
2. (주머니 모드) 폰 기본 녹음기나 다른 기기로 '승차/하차'를 말해 둔다 — 앱은 마이크를 열지 않는다.
3. 앱에서 세션 종료 → 세션 목록 → 편집기에서 이벤트 경계·층·로비·방향 입력 / 음성 동기 입력(녹음상 동기음·발화 시각).
4. 세션 목록에서 체크 → ZIP 만들기 → `adb pull`(경로는 대화상자에 표시: `/sdcard/Android/data/<패키지>/files/exports/…`) 또는 SAF 저장.
5. PC: `python3 tools/validate_session.py gilteuim_xxxx.zip` → `결과: PASS`.

## 건물 프리셋 · split_role · 라벨 종류
| building_id | 이름 | 용도 | 기본 split_role |
|---|---|---|---|
| `inha_60th` | 인하대학교 60주년기념관 | A1: 엘리베이터·계단·대기/통과·입구 재식별 | train |
| `inha_univ_stn` | 인하대역 | A2: 에스컬레이터(+역 엘리베이터) | train |
| `ganseok_stn` | 간석역 | B: 미학습 외부 시험 전용 | test_external |
| `dev_home` | 개발 테스트(집) | 개발자 동작 검증용, **연구 데이터 아님** | dev |
- 최초 실행 시 위 3개가 건물 사전에 자동 등록된다(층·로비는 비어 있음 → 홈의 '건물 등록/수정'에서 현장 입력). 홈플러스·CGV 등은 같은 버튼으로 추가(building_id = `custom_<id>`, 기본 split_role = train).
- `session.json` 에 `building_id`(문자열), `building_row_id`, `split_role` 이 기록된다. split_role 은 세션 시작 전 홈에서 칩으로 바꿀 수 있다.
- 라벨 kind: `elevator / escalator / moving_walk(경사형 무빙워크) / stairs / wait / pass / ordinary` (+ 삭제 표식 `deleted`).
  `moving_walk` 는 분석에서 3클래스 평가 시 neither 로 처리할 예정이다.

## 사용자 테스트 절차서 (앱 실행·진단·수집은 사용자가 직접)
준비물: S25 Ultra, USB 케이블, 이 저장소를 받은 Mac.

**0. 설치 확인**
1. `~/Library/Android/sdk/platform-tools/adb devices -l` → `R3CY10RKJ5B … device` 가 보여야 한다(`unauthorized` 면 폰의 'USB 디버깅 허용' 팝업 승인).
2. 설치(개발용 `main` 빌드를 시험할 때): `adb install -r app/build/outputs/apk/debug/app-debug.apk` → `Success`. 폰 앱 서랍에 **'길트임 감지(개발)'**(`com.gilteuim.logger.detect`)이 생겼는지 확인한다. 현장 수집 앱은 **'길트임 로거'**(`com.gilteuim.logger`)로 별개이며 이 단계에서 바뀌지 않는다. `adb shell pm list packages | grep gilteuim` 으로 두 패키지를 구분할 수 있다.

**1. 권한·절전 설정**
1. 앱 실행 → 홈 화면에서 '세션 시작' 또는 진단 버튼을 처음 누를 때 권한 창: 위치 **정확한 위치 + 대략적 위치 모두 '앱 사용 중에만 허용'**, 알림 허용.
2. 폰 위치(GPS) 설정 ON (꺼져 있으면 앱이 안내 창을 띄운다).
3. 설정 화면 → '앱 정보 열기' → 배터리 **제한 없음**. '배터리 최적화 예외 목록'에서 앱을 예외로. (카드의 '현재 절전 예외' 가 '예(제한 없음)' 가 되는지 확인.)

**2. 진단 실행 (진단 화면, 순서대로)**
1. ① 스냅샷 저장.
2. ② 60초 실효 Hz — '배칭 0' 으로 1회, '배칭 1s' 로 1회 (화면 켠 채, 60초 대기). GRV·PRS 행을 특히 확인.
3. ③ 화면 꺼짐 테스트 — 충전기를 **뽑고**, 시간 15분: (배칭 0, WakeLock ON) → (배칭 0, OFF) → (배칭 1s, ON) → (배칭 1s, OFF). 각각 시작 후 **전원 버튼으로 화면 끄고** 15분 뒤 켠다. 결과 줄의 `gaps>0.5s`·`maxgap`·배터리 %p 를 기록.
   30분 대기/수집 배터리 비교는 시간 30분, '센서 수집' 스위치 OFF 1회 / ON 1회. %p 차이 0 이면 해상도 미달.
4. ④ Wi-Fi 실측 — 화면을 켠 채 약 2분 20초.
5. '결과 ZIP 내보내기' → `adb pull` 경로(다이얼로그에 표시) 또는 '저장…'/'공유'.

**3. 짧은 시험 세션 (건물 앞/실내 아무 곳)**
1. 홈: 건물 선택(예: 인하대학교 60주년기념관), 시작 층/로비, 휴대 방식=주머니 또는 손, split_role 확인 → '세션 시작'. 약 2.5초 뒤 동기음이 울린다.
2. 수집 화면에서 종류를 고르고 [시작]/[끝]을 2~3회(비탑승 wait/pass/ordinary 도 같은 버튼). 폰 기본 녹음기로 '승차/하차' 음성을 남겨도 좋다(앱은 마이크 미사용).
3. 화면을 끄고 1~2분 걷기/대기 → 켜서 '세션 종료'(종료 동기음).
4. 세션 화면 → 방금 세션 탭 → 편집기에서 이벤트 선택, 경계 ±0.1 s, 층·로비·방향 입력 후 '수정본 저장'. (주머니 모드는 '음성 동기 입력'.)

**4. ZIP 내보내기와 PC 검증**
1. 세션 화면에서 세션 체크 → 'ZIP 만들기' → 다이얼로그의 `adb pull` 명령을 PC 에서 실행(또는 '저장…'). 경로의 패키지 이름이 **지금 쓰는 앱**(`com.gilteuim.logger` / `com.gilteuim.logger.detect`)과 같은지 확인한다.
2. `python3 tools/validate_session.py <받은 zip>` → 센서별 Hz·공백, 이벤트 범위, Wi-Fi 관측 나이 출력과 `결과: PASS` 확인. `WARN`/`ERROR` 가 있으면 줄을 그대로 보고.

**5. 수집 직후 품질·탐색 리포트 (사용자가 할 일 3줄)**
1. **ZIP 넣기**: 내보낸 세션 ZIP을 저장소 밖 `~/GilTeuim_data/raw/`에 넣습니다(커밋 금지).
2. **명령 1줄**: `.venv/bin/python -m analysis.intake --raw ~/GilTeuim_data/raw --out ~/GilTeuim_data/runs/$(date +%Y-%m-%d)` 실행.
3. **리포트 열기**: `~/GilTeuim_data/runs/<날짜>/intake_report.md`에서 검증 결과·이상치 경고·기압/가속도 그래프를 확인합니다(자세한 분석 실행법은 [analysis/README.md](analysis/README.md) 참고).

### 개발자 테스트 데이터 (삭제 필요)
- 세션 `64f2d5e0-2f6b-4d20-8537-286053ad2b95` (2026-12-01 02:51 KST, 건물 'TestA', 집에서 약 1분 수집 후 강제 종료 → aborted) 와
  진단 `diag_20261201_024925_info.json`, `diag_20261201_025028_rate.json`(충전 중 측정)은 **개발자 동작 검증용이며 연구 데이터가 아니다.**
  같은 날 만든 개발 세션 `94f19707-8e7d-4159-836f-eccc820f295e`, `44424704-9f0f-4744-be23-e490364b073b`, `13673965-b66a-435b-821d-0903db447337`, `c362c08d-145c-4ada-9ee2-472f864a091f`, `20b760f2-93c4-4251-8a1b-18ae0c150f52`(강제 종료 복구 시험), `25bd3223-5c91-42c5-a6cc-06c9f2157352`, `086078c1-4f67-4bec-ab6c-318258168d35`(강제 종료 복구 시험), `79f459e8-ad49-4aa7-b442-213d76f3babd`(session.json 삭제 후 복구 시험) 도 모두 `dev_home`/`dev` 개발 테스트다.
  실제 수집 전에 세션 화면에서 해당 세션을 길게 눌러 삭제하고, 건물 'TestA' 는 사전에서 쓰지 말 것. 이후 개발 세션은 `dev_home`/`dev` 로 표시한다.

## 세션 폴더 (ZIP 안: `<session_id>/…`)
`session.json`, `sensors.csv`, `wifi.csv`, `scans.csv`, `events.csv` — 형식은 명세 2장 그대로.
- 측정 시각 = `SensorEvent.timestamp`(ns, 부팅 기준), 수신 시각 = `elapsedRealtimeNanos()`; 벽시계는 표시용.
- `ap_id` = HMAC-SHA256(설치별 비밀키, BSSID) 앞 24 hex. 키는 앱 내부에만 있고 내보내지 않는다(앱 삭제 시 키 초기화).
- `events.csv` 는 **전체 revision 이력**(수정 시 원본 보존, revision+1 행 추가). 같은 `event_id` 중 revision 최대가 현재 값.
  삭제는 `kind=deleted` 표식 revision. **라벨 입력(버튼/음성) 시각은 분석 특징에서 제외**해야 한다.
- 비정상 종료 세션은 다음 앱 실행 시 `aborted` 로 표시되며 완성된 행은 보존된다.
- **저장 위치**: 앱 전용 외부 저장소(`getExternalFilesDir`) `/sdcard/Android/data/<패키지>/files/` 아래 — 세션 `sessions/<session_id>/`, ZIP `exports/`, 진단 `diagnostics/`. `<패키지>` 는 현장 수집 앱 `com.gilteuim.logger`, `main` 디버그 빌드 `com.gilteuim.logger.detect` 로 서로 다르고 두 앱의 파일·DB 는 공유되지 않는다. **앱을 삭제하면 이 폴더도 함께 지워지므로 삭제 전에 ZIP 을 PC 로 가져올 것.**

## 검증기
```bash
python3 tools/validate_session.py session.zip [session2.zip | 세션폴더 ...] [--json report.json]
```
행 수, 센서별 실효 Hz·간격 중앙값/p95/최대 공백·0.5 s 초과 공백, t_event 단조성, 이벤트 범위·revision 연속성,
Wi-Fi 관측 나이 분포(5 s 초과 비율), ap_id 가 원 BSSID 형식이 아닌지, 능동 요청 120 s 내 ≤4회를 검사한다. 오류 시 종료 코드 1.
샘플: `./gradlew test` 가 실제 writer 로 `app/build/sample/sample_session.zip` 을 만든다 →
`python3 tools/validate_session.py app/build/sample/sample_session.zip`.

## [로비 도착] 버튼 (로비 재식별용 승차 전 Wi-Fi 관측)
승차 순간에 [시작]을 누르면 스캔 결과가 승차 후에 도착한다. 그래서 **승강장(로비)에 도착하는 즉시 [로비 도착]을 먼저** 눌러 신선한 스캔을 확보한다. **스캔 결과는 요청 후 약 6초 뒤에 도착**하므로(실측 5.7~6.0 s) 승차 6초 이상 전에 누른다.
- **탑승·비탑승(wait/pass) 모두 같은 방식**으로, 승강장에 도착할 때마다 누른다(동작 단서 누출 방지). 일반 비탑승(ordinary)은 선택.
- 스캔 요청 전용이다: `events.csv` 라벨에는 영향이 없고 `scans.csv` 에 `source=lobby_mark` 행으로 남는다. 토큰 버킷(120 s 내 4회)을 지키며, 한도에 걸리면 `status=bucket_denied` 로 기록되고 화면에 대기 시간이 표시된다. 앱이 전경(화면 켬)일 때만 동작(손 휴대 세션용).
- 이미 진행 중인 스캔이 있으면 그 결과가 `lobby_mark` 로 표시된다.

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
- **Wi-Fi 관측 나이(실측)**: 전체 채널 스윕 스캔(약 6초 소요)에서 `ScanResult.timestamp` 는 AP 별 채널 방문 시각이라, 수신 시점 기준 2.4 GHz AP 는 5.3~6.0 s 전, 5 GHz(마지막 채널)는 약 0.09 s 전이었다.
  분석 규칙 '5 s 초과 = 결측' 을 그대로 쓰면 2.4 GHz AP 대부분이 탈락한다 → 분석 쪽에서 문턱(예: 스캔 소요시간 보정)이나 5 GHz 우선 사용을 결정할 것. 앱은 원자료만 저장한다.
- Android 17(API 37) 동작 변경은 S25 Ultra(API 37)에서 `location` FGS 시작·센서 수신·Wi-Fi 수동 수신이 정상 동작함을 확인한 범위에서만 점검했다. 그 외 API 37 변경은 진단 결과로 이어서 확인할 것.

- 수집 중인 세션은 세션 화면에서 삭제·편집·내보내기가 막혀 있다(서비스가 파일을 쓰는 중). 종료 후 가능.
- 진단 결과의 `coverage_pct`(= 0.5 s 이하 간격으로 실제 관측된 시간 ÷ 창 길이, 중간에 센서가 잠든 구간은 제외 — 첫~끝 span 이 아님) 와 ` / head_gap_ms / tail_gap_ms / max_gap_incl_edges_ms / gaps_over_500ms_incl_edges / no_samples` 는 **진단 창 전체 대비** 커버리지다.
  센서가 잠들어 마지막 샘플 이후 아무것도 오지 않아도(샘플 사이 간격만 보면 공백 0으로 보임) 꼬리 공백으로 드러나며, 샘플이 하나도 없으면 `no_samples=true`·커버리지 0 이다. 화면 꺼짐 판정은 이 값으로 한다.
- Wi-Fi 진단은 앱이 전경일 때만 요청한다(전경이 아니면 토큰을 쓰지 않고 `skipped=background` 로 기록). 결과 브로드캐스트는 `startScan()` 이 성공한 요청에만 매칭된다.
- 수집 중 파일 쓰기에 실패하면(저장 공간 부족 등) 세션을 중단하고 `aborted` + `write_error` 로 표시한 뒤 알림/대화상자로 알린다. 행 수는 실제 파일 내용으로 다시 센다.
- 비정상 종료 세션은 하트비트·센서 마지막 행·이벤트 시각 중 가장 늦은 값으로 종료 시각을 복구하고, 진행 중이던 이벤트는 그 시각에서 닫으며, 행 수를 `session.json` 에도 반영한다(`recovered_from_abort`).
- 편집기는 이벤트 경계가 세션 구간을 벗어나면 저장을 거부하고 문제의 경계를 알려 준다. 진단 실행 중에는 수집을 시작할 수 없다.
- 세션 종료 시 `events.csv`/`session.json` 은 임시 파일 → 원자적 교체로 쓰고, 둘 중 하나라도 실패하면 `completed` 로 확정하지 않고 `aborted` + `write_error` 로 표시한다(이전 복구용 사본 유지).
- Wi-Fi/scans 쓰기 실패도 센서 쓰기 실패와 같이 즉시 수집을 중단하고 알린다. 내보내기는 필수 5개 파일 중 하나라도 없으면(내보내는 중 세션 삭제 등) 실패 처리하고 부분 ZIP 을 지운다.
- 비정상 종료 복구는 백그라운드 스레드에서 수행하며(복구가 끝나기 전엔 해당 세션이 recording 으로 보여 보호됨), 종료 시각은 센서 행·이벤트·wifi/scans 시각·하트비트 중 가장 늦은 값, 동기음(`sync_beeps`)은 Room 기록에서 복원한다.
- 종료 상태는 필수 파일(`events.csv`, `session.json`)을 모두 쓴 뒤에만 확정한다. 정상 종료든 복구든 파일 쓰기에 실패하면 Room 에 `recording` 을 그대로 두어 **다음 앱 실행 때 복구를 다시 시도**한다(그동안 해당 세션은 삭제·편집·내보내기가 막힌다). 복구는 프로세스 전체에서 한 번에 하나만 실행된다.
- 종료가 수락된 뒤에는 [시작]/[끝]/[로비 도착]/[세션 종료] 가 모두 비활성화되고 서비스도 마킹 명령을 무시한다. 종료 중 처음 드러난 쓰기 실패도 알림/대화상자로 한 번 알린다.
- `validate_session.py` 는 ZIP/폴더 로딩 중 UTF-8·CRC 오류를 해당 세션에만 기록하고 나머지를 계속 검증하며, 열 수 없는 입력은 입력 경로 이름으로 보고한다.
- 복구 시 `session.json` 이 없거나 읽을 수 없으면 Room 에 남은 값으로 필수 키를 재구성한다(`metadata_reconstructed=true`, 알 수 없는 `device/sensors/wake_lock_used/permissions` 등은 null/빈 값으로 `unavailable_fields` 에 명시). 검증기는 이를 WARN 으로 알린다.

## 실시간 탑승 감지 · 확인 알림 · 시설 기록 · 지오펜스 통합
기존 현장 수집 모드(`CollectionService`, `CollectActivity`, 파일 포맷)를 그대로 유지한 채, 아래 기능을 별도 서비스·화면·Room v3 스키마로 통합했다.

- **개발 빌드 패키지 분리**: `debug` 빌드는 `applicationIdSuffix ".detect"`(앱 이름 `길트임 감지(개발)`)로 설치되어 기존 현장 수집 앱(`com.gilteuim.logger`)과 데이터·DB·알림을 공유하거나 덮어쓰지 않는다(이 README 맨 위 '앱이 두 개다' 참고).
- **실시간 감지 엔진 (`detect/engine/`)**: `analysis/export_model.py`(schema v2)가 내보낸 `app/src/main/assets/model_export.json` 을 읽어 100 Hz 인과 전처리(>0.5 s 공백 결측), 70차원 특징(중력 정렬 + 상대 기압 + 8 s 과거 문맥), 로지스틱 회귀(및 선택적 GBM) 추론, 사건 디코딩(`decoding.py` 동치), 층·로비 재식별(`reid.py` 동치: Δ기압 층 추정 + 승차 전 15 s 신선 Wi-Fi 상위 5 AP Jaccard + 승차 전 2 s 자기장 중앙값/IQR)을 순수 Java로 실행한다. 현재 assets 에는 합성 더미 모델이 들어 있으며, 최종 확정 모델이 나오면 `model_export.json` 파일만 교체하면 된다.
- **일치 검증 (JUnit)**: `DetectionEngineParityTest` 가 분석 파이프라인 참조 벡터(`java_reference_vectors.json`, `raw_stream_reference.json`, `decoding_reference.json`, `gbm_reference_vectors.json`)와 Java 출력이 허용 오차(특징 1e-6, 확률 1e-5) 이내로 일치함을 검증한다(실측 창당 ~1 ms, 2초 출력 주기 대비 여유).
- **확인 알림 & 시설 기록**: 사건 1건당 알림 1개([맞아요] / [반대 수단] / [아니에요] 명시적 `FLAG_IMMUTABLE` BroadcastReceiver + `goAsync`, 본문 탭 → `RideConfirmActivity`). 미응답·알림 권한 거절 시 앱 내 `건물별 시설 기록`(`FacilitiesActivity` → `BuildingDetailActivity`)의 미확정 섹션에서 확인 가능. 확인된 탑승만 건물별 엘리베이터 N대·에스컬레이터 M대로 집계되며, 시설 이름/위치 변경·병합·삭제를 지원한다.
- **지오펜스 & 수동 시작**: 건물 사전에 위도·경도·반경(기본 200 m, "현재 위치로 채우기" 포함)을 저장하면 `GeofencingClient`(`FLAG_MUTABLE` 명시적 PendingIntent)로 등록되고 재부팅 후 자동 재등록된다. ENTER 시 백그라운드 위치 권한이 있으면 `location` FGS 감지 자동 시작, 없으면 진입 안내 알림(탭 → 전경 시작). EXIT 또는 15분 무이동 시 자동 종료. 지오펜스 지연에 대비해 홈의 "지금 감지 시작" 버튼과 빠른 설정 타일(`DetectTileService`)을 제공한다.
- **감지 모드 원자료 보존(기본 켬)**: 설정에서 끌 수 있으며, 켜져 있으면 수집기와 같은 포맷(`split_role=dev`, `session_mode=detect`, 알림 응답 라벨 `source=notification`)으로 저장된다. `tools/validate_session.py` 도 `source=notification` 을 허용한다.
