# 길트임(Gil-Teuim) Python 분석 파이프라인

[Android 수집 앱](../docs/collection.md)의 세션 폴더나 ZIP(`session.json`, `sensors.csv`, `wifi.csv`, `scans.csv`, `events.csv`)을 사용합니다. 신호 전처리, 창 분할, 특징 조합별 학습·튜닝과 사건 디코딩을 거쳐 창·사건·승강장 재식별 평가와 부트스트랩을 수행합니다. Markdown 보고서와 PNG 그림, 앱용 모델과 참조 벡터를 내보냅니다.

사전 등록 연구 설계 및 H1 판정 기준은 [PREREGISTRATION.md](PREREGISTRATION.md)를 참고하세요.

## 0. 현장 수집과 품질 검사

부평역 재식별은 학습·평가 모두 ‘오늘의 수집’ → 메뉴 → ‘고급(건물·감지)’에서 부평역을 선택하고 ‘시작 층’과 ‘데이터 분할(split_role)’을 지정한 뒤 ‘세션 시작’을 누릅니다. 학습용은 `train`, 별도 내부 시험용은 `test_internal`입니다. 역 카드로 시작하면 기압 기준인 `start_floor`가 비어 층과 승강장을 추정할 수 없습니다. 이벤트의 출발층을 나중에 입력해도 이 값은 채워지지 않습니다.

1. 앱이 만든 ZIP의 파일명을 유지해 저장소 밖 수집 폴더에 복사합니다. 아래 환경을 준비한 뒤 수집 폴더는 `DATA_DIR`, 날짜별 검사 결과 폴더는 `QC_DIR` 환경 변수에 지정합니다.
2. `python -m analysis.intake --raw "$DATA_DIR" --out "$QC_DIR"`를 실행합니다. 동결 전 간석역·혼합·구성 미상 ZIP의 품질 검사는 이 명령으로만 진행합니다. 간석역은 메타데이터만 확인합니다. 단독 검증기는 모든 세션의 원자료를 읽으므로 이 ZIP에 직접 실행하지 않습니다.
3. 결과 폴더의 `intake_report.md`에서 간석역 잠금과 다른 역의 검증 결과, 수단별·휴대 방식별 진행률, 이상치 경고, 기압·가속도 그래프를 확인합니다. 탐색 특징 분포는 학습 자료로만 만듭니다.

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
중복된 세션은 분석 입력에서 한 번만 포함합니다. `OUT_DIR`에 학습 결과 폴더를 지정합니다.

```bash
python -m analysis.run --data "$DATA_DIR" --out "$OUT_DIR"
```
- `ganseok_stn` (`test_external`) 세션은 자동으로 제외되며, 동결된 모델과 문턱의 SHA-256 해시가 `<out>/freeze_manifest.json`에 저장됩니다.
- 부평역 연구 세션이 모두 학습용이고 2개 이상이면 한 세션씩 빼고 로비 재식별을 평가합니다(LOSO). 평가 세션을 제외한 학습 자료로 전처리 통계와 탐지기를 다시 학습하고, 검증 자료로만 문턱을 조정합니다. 평가할 수 없는 세션도 실제 탑승 수와 도착층·출발 로비 기록률에 포함합니다. 미탐 수는 탐지기를 실행한 모든 세션에서 집계합니다. 부평역에 검증 세션이 있고 내부 시험 세션이 없으면 개정 2.3에 따른 평가 대상에서 제외합니다.
- 산출물:
  - `report.md`, `figures/*.png`, `results.json`
  - `freeze_manifest.json`
  - `model_export.json`, `java_reference_vectors.json`

### 2.2 2단계: 동결 후 외부 시험 건물 B(`ganseok_stn`) 잠금 해제 평가
1단계의 `OUT_DIR`을 유지하고 별도 외부 시험 결과 폴더를 `EXTERNAL_DIR`에 지정합니다.

```bash
python -m analysis.run \
  --data "$DATA_DIR" \
  --out "$EXTERNAL_DIR" \
  --unlock-external-test \
  --freeze-manifest "$OUT_DIR/freeze_manifest.json"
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
실제 수집 자료와 분리한 빈 폴더를 `SYNTH_DIR`과 `SYNTH_OUT`에 지정해 합성 데이터로 시험할 수 있습니다. 보고서 상단에 검증용 경고가 표시됩니다.
```bash
python -m analysis.synthetic --out "$SYNTH_DIR"
python -m analysis.run --data "$SYNTH_DIR" --out "$SYNTH_OUT"
```
