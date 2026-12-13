# 길트임

길트임은 등록한 역이나 건물 근처에서 스마트폰 센서만으로 엘리베이터와 에스컬레이터 탑승을 감지하는 Android 앱이다. 탑승 후보가 생기면 “엘리베이터를 타셨나요?”처럼 알림으로 묻는다. 사용자가 확인한 기록이 쌓이면 지도에서 건물별 승강설비 수와 층·로비 정보를 볼 수 있다.

| 앱 | 빌드와 패키지 | 용도 |
|---|---|---|
| 길트임 | `debug` · `com.gilteuim.logger.detect` | 지도에서 감지 범위 설정, 지오펜스 진입 시 자동 감지, 탑승 확인과 시설 기록 |
| 길트임 (데이터 수집) | `field` · `com.gilteuim.logger` | 역별 체크리스트에 따라 센서 신호를 기록하고 탑승·비탑승 구간에 라벨 부여 |

## 탑승 한 건이 기록되기까지

센서 → 2초 창의 특징 추출 → 모델 추론 → 사건 디코더 → 탑승 확인 알림 → Room에 사용자 응답 저장 → 지도 갱신

[Android 앱](app/)의 [공통 코드](app/src/main/java/com/gilteuim/logger/)는 역할별로 나뉜다.

- `geofence/`가 등록한 범위의 진입과 이탈을 처리하고 `detect/`가 탑승을 판정해 알림을 보낸다.
- `collect/`는 센서와 Wi-Fi 관측을 기록한다. `core/`에는 수집 목표와 시간 변환, `diag/`에는 기기 진단이 있다.
- `data/`는 Room에 세션과 시설 기록을 저장한다. 수집·편집 화면은 `ui/`, 지도 화면은 [debug의 map 패키지](app/src/debug/java/com/gilteuim/logger/map/)에 있다.

[analysis/](analysis/)에서 모델을 학습·평가하고 앱용 모델을 내보낸다. [tools/](tools/)는 수집한 세션을 검증한다. [docs/](docs/)에는 설치, 수집, 진단 절차가 있다.

## ELESON과의 차이

He·Xia·Chan의 [ELESON](https://doi.org/10.1109/TMC.2025.3586618)(IEEE TMC, 2025)은 쇼핑몰 10곳에서 가속도·자이로·자기장 9축 신호를 100 Hz로 수집하고 2초 창마다 이동 상태를 분류했다. 기압계는 사용하지 않았다. [논문 원문](https://cse.hkust.edu.hk/~gchan/papers/TMC25_ELESON.pdf)에 따르면 엘리베이터·에스컬레이터 평균 F1은 약 0.89였고, 신뢰도가 낮은 5%의 판정을 보류했을 때는 0.92였다.

길트임에서는 한 번의 탑승이 여러 창에 걸쳐도 한 건으로 묶어 시작과 끝을 찾는다. 휴대폰이 기울어져도 수직 가속도를 구할 수 있도록 `TYPE_GAME_ROTATION_VECTOR`로 중력 방향을 맞춘다. 상대 기압의 기울기와 현재 창을 포함한 최근 8초의 신호도 쓴다.

자동 감지 모드에서는 지오펜스로 센서를 가동할 장소를 한정한다. 층을 추정할 기준이 있으면 기압으로 구한 층과 탑승 전 Wi-Fi·자기장 패턴을 조합해 같은 승강장인지 추정한다. 사용자는 수단과 위치를 바로잡거나 잘못된 탑승 후보를 거절할 수 있다.

## 평가 범위

[사전 등록 개정 2](analysis/PREREGISTRATION.md)에 따라 부평역·동암역 자료로 학습하고 백운역 자료로 검증한다. 모델과 판정 기준을 고정한 뒤 간석역 자료를 외부 시험에만 쓴다. 부평역 승강장 재식별은 별도로 평가한다. 학습용과 평가용 모두 [고급 화면에서 시작 층과 데이터 분할을 지정](docs/collection.md)해야 한다.

현재 [앱에 포함된 모델](app/src/main/assets/model_export.json)은 합성 데이터로 만든 시험용 모델이다. 실제 탑승 성능은 평가 진행 중이다. 한 사람이 Galaxy S25 Ultra 한 대로 경인선 네 역과 부평역 연계 상가에서 수집하는 조건이라 다른 기기나 환경에 일반화하기 어렵다.

## 실행

JDK 21과 Android SDK 37을 준비하고 저장소 루트에서 실행한다.

```sh
./gradlew test assembleDebug assembleField
```

`app/build/outputs/apk/` 아래에서 감지용은 `debug/app-debug.apk`, 수집용은 `field/app-field.apk`를 골라 설치한다. `local.properties`에 `MAPS_API_KEY`가 있으면 Google 지도를 쓰고, 없으면 OpenStreetMap을 쓴다.

Python 3.12 환경에서 `python -m pip install -r requirements.txt`로 [의존성](requirements.txt)을 설치한다. 간석역 또는 여러 역이 든 ZIP의 동결 전 품질 검사는 [analysis.intake](analysis/README.md)만 쓴다. 학습·검증을 실행할 때는 세션 폴더를 `DATA_DIR`, 결과 폴더를 `OUT_DIR` 환경 변수에 지정한다.

```sh
python -m analysis.run --data "$DATA_DIR" --out "$OUT_DIR"
```

[설치와 자동 감지](docs/setup.md) · [현장 수집과 ZIP 검증](docs/collection.md) · [기기 진단](docs/diagnostics.md) · [분석과 외부 시험](analysis/README.md)
