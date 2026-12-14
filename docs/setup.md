# 두 앱 설치와 탑승 감지

## 어떤 APK를 설치할까

| 용도 | 앱 이름 | 패키지 | APK |
|---|---|---|---|
| 지도와 탑승 감지 | 길트임 | `com.gilteuim.logger.detect` | `app/build/outputs/apk/debug/app-debug.apk` |
| 현장 라벨링 | 길트임 (데이터 수집) | `com.gilteuim.logger` | `app/build/outputs/apk/field/app-field.apk` |

두 앱은 한 기기에 함께 설치할 수 있다. Room DB, 세션 파일, 진단 결과와 알림 채널은 각각 관리한다. 현장 수집은 한 앱에서 이어가야 기록과 Wi-Fi 식별자가 섞이지 않는다.

기존 ‘길트임 로거’(PR #2, `9a14d1a`)는 지금의 수집 앱과 같은 패키지다. 이미 수집 중이라면 그대로 사용한다. 업데이트가 필요하면 먼저 ZIP을 백업하고 같은 서명으로 만든 `field` APK를 선택한다. `debug`에만 `.detect` 접미사가 붙는다. 두 빌드 모두 디버그 서명을 쓴다.

## 빌드와 설치

1. JDK 21을 설치한다. macOS에서 Homebrew를 쓰면 `brew install openjdk@21` 후 `export JAVA_HOME="$(brew --prefix openjdk@21)"`으로 지정할 수 있다. Java 소스 호환 버전은 17이다.
2. Android Studio에서 SDK Platform 37, Build Tools 36.0.0 이상, Platform Tools를 준비한다. SDK 경로는 Android Studio가 만든 `local.properties`의 `sdk.dir` 또는 `ANDROID_HOME`으로 지정한다. 명령줄에서 `adb`가 실행되는지 확인한다.
3. Google 지도를 쓰려면 해당 패키지와 서명에 맞는 Maps SDK for Android 키를 `local.properties`의 `MAPS_API_KEY`에 설정한다. 이 파일은 커밋하지 않는다. 값이 비어 있으면 osmdroid로 OpenStreetMap을 표시한다. 키 인증 실패 시 자동 전환되지는 않는다.
4. 저장소 루트에서 `./gradlew test assembleDebug assembleField`를 실행한다. [빌드 설정](../app/build.gradle)은 minSdk 31, targetSdk 36, compileSdk 37이다.
5. 휴대폰의 개발자 옵션에서 USB 디버깅을 켜고 연결을 허용한다. `adb devices -l`에서 상태가 `device`인지 확인한다. `unauthorized`이면 휴대폰의 승인 창을 확인한다.

`SERIAL`에 대상 기기 번호를 지정하고 필요한 설치 명령만 골라 실행한다. 성공하면 `Success`가 표시된다. 서명이 맞지 않으면 기존 앱을 지우지 말고 서명을 확인한다.

```sh
# 감지 앱
adb -s "$SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
```

```sh
# 현장 수집 앱을 설치하거나 업데이트할 때만
adb -s "$SERIAL" install -r app/build/outputs/apk/field/app-field.apk
```

`adb -s "$SERIAL" shell pm list packages | grep gilteuim`으로 설치한 패키지를 구분한다. 각 앱의 전용 외부 저장소(`getExternalFilesDir`) 아래에 `sessions/<session_id>/`, `exports/`, `diagnostics/`가 있다. 앱을 삭제하면 해당 앱의 파일과 내부 식별 키도 지워지므로 ZIP을 먼저 PC에 복사한다.

## 지도에서 감지 시작하기

1. 길트임에서 메뉴 → 권한 설정을 연다. 기기 위치를 켜고 정확한 위치를 앱 사용 중에 허용한다. 자동 감지가 필요하면 앱 정보 → 권한 → 위치에서 ‘항상 허용’을 선택한다. 알림도 허용한다.
2. 역 마커를 누른다. 기본 위치는 OpenStreetMap의 대략적인 역 좌표다. 실제 위치가 다르면 역을 선택한 상태에서 지도를 길게 눌러 옮긴다. 빈 곳에 건물을 추가할 때는 선택을 해제하고 길게 누른다.
3. ‘감지 범위 수정’에서 반경을 확인하고 ‘이곳에 들어오면 자동으로 감지하기’를 켠 뒤 저장한다. 기본 반경은 200m이고 슬라이더 범위는 50~500m다.
4. 해당 역 카드에서 ‘자동 감지 대기’를 확인한다. 원만 보이거나 ‘자동 감지 설정 확인’이 뜨면 위치와 권한을 확인하고 지도로 돌아온다. 지도를 다시 열면 앱이 등록 상태를 갱신한다.

반경에 들어가면 감지를 시작한다. Android가 자동 시작을 거부하면 시작 안내 알림이 올 수 있다. 진입 감지가 늦으면 건물 카드의 ‘직접 감지하기’나 빠른 설정의 ‘길트임 감지’를 쓴다. 출발층을 알면 수동 시작 때 입력한다. 정확한 위치를 허용하지 않으면 화면을 켜고 Wi-Fi 없이 센서만 쓰는 수동 감지가 가능하다.

## 알림과 시설 기록

자동 감지 중에는 역을 나갈 때까지 기다렸다가 확인할 탑승이 있으면 방문당 한 번만 알린다. 움직임이 없어 감지가 먼저 멈춰도 방문은 역을 나갈 때 끝난다. 자동 방문과 별개로 직접 시작한 감지는 종료할 때 알린다.

- 한 건이면 ‘네, 탔어요’ 또는 ‘안 탔어요’를 선택한다. 수단·층·승강장·시설 이름은 ‘탑승 정보 수정하기’에서 바꿀 수 있다.
- 여러 건이면 알림의 ‘기록 확인하기’를 누르고 시간별로 답한 뒤 ‘저장’을 누른다. ‘상세 수정’에서 바꾼 내용은 목록에 적용한 뒤 함께 저장한다.
- ‘잘 모르겠어요’, ‘보류’와 응답하지 않은 기록은 미확인으로 남는다. 지도에서 해당 역의 ‘최근 탑승’ 또는 메뉴 → ‘시설 기록과 탑승 확인’에서 다시 열 수 있다.

확인된 탑승을 시설에 연결한다. 같은 설비를 여러 번 타도 지도에는 등록된 시설 수가 표시된다. 시설 기록에서 이름과 위치를 바꾸고 중복 시설을 병합하거나 삭제할 수 있다. 감지 원자료 저장은 기본으로 켜져 있고 설정에서 끌 수 있다. 저장한 세션은 `session_mode=detect`, `split_role=dev`이며 알림 응답 라벨의 출처는 `notification`이다.

## 구현과 검증

- Java와 XML Views, Material 3 다이내믹 컬러, Room 2.8.5(`annotationProcessor`, DB 버전 4)를 쓴다. [공통 패키지](../app/src/main/java/com/gilteuim/logger/)의 `ui/`에 홈·수집·세션·편집·진단·설정 화면과 `TimelineView`가 있다. `data/`는 건물·층·로비, 세션·이벤트 이력, 탑승 후보와 시설을 관리한다.
- `debug`는 [실측 학습 모델](../app/src/debug/assets/model_export.json)과 [판정 설정](../app/src/debug/assets/decoder_config.json)을 함께 읽는다. [공통 자산](../app/src/main/assets/model_export.json)은 합성 데이터 기반 시험용 모델이다. 100Hz 격자에서 0.5초 초과 공백을 결측 처리하고 2초마다 70개 특징을 계산한다.
- 같은 수단의 확률이 두 구간 연속 0.7 이상이면 첫 구간부터 탑승 후보로 본다. 같은 수단의 6초 이하 공백을 합치고 12초 이상인 구간만 검사한다.
- 시각을 보정하기 전에 병합된 공백까지 포함해 2초별 기압 변화량을 더한다. 합의 절댓값이 0.28 hPa 이상이고 각 변화량의 절댓값을 더한 값의 60% 이상이어야 한다. 유효한 기압값이 80% 미만이면 이 검사를 건너뛴다.
- 통과한 구간의 시작은 4초 앞당기고 끝은 약 0.221초 늦추되 감지 시간 안으로 제한한다. 역을 나갈 때 마지막 구간에도 같은 규칙을 적용하고, 확인할 탑승이 남아 있으면 방문당 한 번만 묻는다.
- `DetectionEngineParityTest`는 [참조 벡터](../app/src/test/resources/)의 `java_reference_vectors.json`, `raw_stream_reference.json`, `decoding_reference.json`, `gbm_reference_vectors.json`을 이용한다. 특징 허용 오차는 1e-6, 확률은 1e-5다. 기존 기기 점검에서 기록한 창당 약 1 ms는 처리 시간이며 실측 탑승 정확도와는 별개다.
- `GeofencingClient`에는 명시적인 가변 PendingIntent를 전달하고 재부팅 후 재등록을 시도한다. `debug`의 [방문 확인 화면](../app/src/debug/java/com/gilteuim/logger/visit/VisitActivity.java)은 알림에 연결된 방문의 미확인 탑승만 다룬다. 단건 알림의 즉시 응답은 `VisitAnswer`에서 처리한다.

[현장 수집](collection.md) · [기기 진단](diagnostics.md) · [첫 화면](../README.md)
