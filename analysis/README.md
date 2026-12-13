# 길트임(Gil-Teuim) Python 분석 파이프라인

실제 Android 수집 앱(`ao/sensor-logger-app/root`)이 내보낸 세션 폴더 또는 ZIP 아카이브(`session.json`, `sensors.csv`, `wifi.csv`, `scans.csv`, `events.csv`)를 입력으로 받아, 전처리 → 창 분할 → 분리 비교(ablation) 학습·튜닝 → 사건 디코딩 → 창/사건/부트스트랩/입구 재식별 평가 → Markdown+PNG 리포트 → Java 이식용 모델 및 참조 테스트 벡터 내보내기까지 한 번에 실행합니다.

사전 등록 연구 설계 및 H1 판정 기준은 [PREREGISTRATION.md](PREREGISTRATION.md)를 참고하세요.

## 0. 현장 수집 후 사용자가 할 일 (3줄 요약)

1. **ZIP 넣기**: 폰에서 내보낸 세션 ZIP 파일을 저장소 밖 `~/GilTeuim_data/raw/` 폴더에 복사합니다(저장소 커밋 금지).
2. **명령 1줄**: `.venv/bin/python -m analysis.intake --raw ~/GilTeuim_data/raw --out ~/GilTeuim_data/runs/$(date +%Y-%m-%d)` 실행 (`validate_session.py` 검증·경인선 4개 역 목표 대비 수단×휴대방식 진행률·이상치 경고·기압/가속도 그래프·`train` 전용 탐색 특징 분포 생성, 건물 B `ganseok_stn`은 자동 잠금 유지; 실제 시설이 없는 항목은 `--no-facility <역>:<수단>`으로 목표 제외 가능).
3. **리포트 열기**: `~/GilTeuim_data/runs/<날짜>/intake_report.md`를 열어 `PASS` 여부와 경고 항목을 확인합니다.

역별 표에서 기본 역할과 실제 역할별 세션 수를 확인하세요. 수단별 수량과 시간은 역 전체 합계이며, 기본 역할 세션이 없으면 완료 판정을 보류합니다. 각 수단에서 어느 한 휴대 방식도 50%를 넘으면 안 됩니다. 일반 활동은 시간으로 계산합니다. 시설이 없을 때는 `--no-facility 동암역:계단`처럼 역과 수단을 모두 지정하세요.

부평역 엘리베이터 목표는 상가 여러 층 6회와 역사 4회입니다. 앱 내보내기 파일만으로 두 장소를 구분할 수 없어 총 10회를 채워도 ‘미확인’으로 표시하며, 현장 기록으로 따로 확인해야 합니다.

직접 추가한 장소는 등록된 역 이름이나 지원하는 위치 표기를 사용하세요. `Bupyeong Station`과 `부평 지하상가`는 부평역으로 집계하지만, `Bupyeong Market Station`은 별도 장소로 유지합니다. 간석역의 외부 시험 잠금은 현장 메모가 붙은 이름에도 적용됩니다.

부평역은 엘리베이터 승강장 2곳 이상에서 각각 2회 이상 출발층·로비와 ‘로비 도착’ 버튼 기록이 함께 있어야 합니다. 같은 로비 이름도 층이 다르면 별도 승강장입니다. `1`, `1F`, `1층`은 같은 층으로 보며, 출발층이 비어 있는 탑승은 별도 표시하고 준비도에서 제외합니다.

같은 세션의 직전 탑승 종료부터 이번 탑승 시작까지(첫 탑승은 세션 시작부터) `scans.csv`에 남은 `lobby_mark` 요청을 탑승당 한 번만 셉니다. 스캔이 거절돼도 버튼 기록은 인정하며, Wi-Fi 관측의 유효성은 분석에서 별도로 판정합니다.

## 1. 환경 설정 (Python 3.12 권장)

```bash
python3.12 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
```

## 2. 실행 방법

### 2.1 1단계: 학습·검증·내부시험 및 모델 동결 (외부 시험 건물 B 잠금 상태)
```bash
python -m analysis.run --data /path/to/sessions --out /tmp/gilteuim_run
```
- `ganseok_stn` (`test_external`) 세션은 자동으로 제외되며, 동결된 모델과 문턱의 SHA-256 해시가 `<out>/freeze_manifest.json`에 저장됩니다.
- 부평역 연구 세션이 모두 학습용이고 2개 이상이면 한 세션씩 빼고 로비 재식별을 평가합니다(LOSO). 평가 세션을 제외한 학습 자료로 전처리 통계와 탐지기를 다시 학습하고, 검증 자료로만 문턱을 조정합니다. 평가할 수 없는 세션도 실제 탑승 수와 도착층·출발 로비 기록률에 포함합니다. 미탐 수는 탐지기를 실행한 모든 세션에서 집계합니다. 부평역에 검증 세션이 있고 내부 시험 세션이 없으면 개정 2.3에 따른 평가 대상에서 제외합니다.
- 산출물:
  - `report.md`, `figures/*.png`, `results.json`
  - `freeze_manifest.json`
  - `model_export.json`, `java_reference_vectors.json`

### 2.2 2단계: 동결 후 외부 시험 건물 B(`ganseok_stn`) 잠금 해제 평가
```bash
python -m analysis.run \
  --data /path/to/sessions \
  --out /tmp/gilteuim_run_external \
  --unlock-external-test \
  --freeze-manifest /tmp/gilteuim_run/freeze_manifest.json
```
- `--freeze-manifest`의 동결 해시가 현재 학습·검증 산출물과 일치하지 않으면 코드 수준 잠금(`ExternalTestLockError`)으로 즉시 중단됩니다.

### 2.3 선택 옵션
- `--full-factorial`: 핵심 5개 모델(`baseline`, `+gravity`, `+pressure`, `+context`, `full`) 대신 2×2×2 전체 8개 조합 평가
- `--classifier gbm`: 기본 로지스틱 회귀(`logreg`) 대신 소형 트리(`gbm`)로 비교
- `--bootstrap 2000`: 세션 단위 짝지은 부트스트랩 반복 횟수
- `--wifi-max-age-s 15.0`: 로비 재식별 Wi-Fi 관측 창 기본값(초). `t_recv <= t_board` 및 `t_seen >= t_board - W` 조건을 적용하며 5/10/15/20 s 민감도 표를 함께 보고합니다.

## 3. 합성 데이터 검증 및 테스트 실행

```bash
pytest -v
```
또는 합성 데이터를 생성해 CLI를 직접 실행할 수 있습니다 (합성 결과 리포트 상단에 비연구 검증용 경고가 표시됩니다):
```bash
python -m analysis.synthetic --out /tmp/gilteuim_synth_data
python -m analysis.run --data /tmp/gilteuim_synth_data --out /tmp/gilteuim_synth_out
```
