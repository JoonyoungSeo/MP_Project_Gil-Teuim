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
3. ‘반경 편집’에서 범위를 확인하고 ‘진입 시 자동 감지’를 켠 뒤 저장한다. 기본 200 m, 슬라이더 범위 50~500 m다. 기존 건물 사전에서는 ‘현재 위치로 채우기’도 가능하다.
4. ‘감시 대기’를 확인한다. 원만 표시된 상태에서는 자동 감지가 꺼져 있을 수 있다. 반경에 들어가면 해당 건물의 탑승 감지가 시작된다. 이탈하거나 15분간 움직임이 없으면 종료된다. 겹치는 구역에서는 대기하던 다른 건물의 감지가 이어질 수 있다.

정확한 위치와 백그라운드 위치가 있어야 지오펜스를 등록한다. Android가 진입 시 자동 시작을 거부하면 시작 안내 알림이 올 수 있다. 진입 감지가 늦으면 건물 카드의 ‘지금 감지 시작’이나 빠른 설정의 ‘길트임 감지’를 쓴다. 출발층을 알면 수동 시작 때 입력한다. 정확한 위치를 허용하지 않으면 화면을 켜고 Wi-Fi 없이 센서만 쓰는 수동 감지가 가능하다.

## 알림과 시설 기록

한 건의 탑승 후보에 질문 알림 하나가 뜬다. ‘맞아요’로 확인하거나 실제로 탄 수단을 선택해 정정한다. 타지 않았다면 ‘아니에요’를 누른다. 본문을 누르면 지도에서 해당 건물과 후보가 열리고 ‘탑승 확인·수정’으로 이어진다. 응답하지 않았거나 알림을 꺼 두었다면 ‘시설 기록 · 미확정 탑승’에서 처리한다.

확인된 탑승을 시설에 연결한다. 같은 설비를 여러 번 타도 지도에는 등록된 시설 수가 표시된다. 시설 기록에서 이름과 위치를 바꾸고 중복 시설을 병합하거나 삭제할 수 있다. 감지 원자료 저장은 기본으로 켜져 있고 설정에서 끌 수 있다. 저장한 세션은 `session_mode=detect`, `split_role=dev`이며 알림 응답 라벨의 출처는 `notification`이다.

## 구현과 검증

- Java와 XML Views, Material 3 다이내믹 컬러, Room 2.8.5(`annotationProcessor`, DB 버전 4)를 쓴다. [공통 패키지](../app/src/main/java/com/gilteuim/logger/)의 `ui/`에 홈·수집·세션·편집·진단·설정 화면과 `TimelineView`가 있다. `data/`는 건물·층·로비, 세션·이벤트 이력, 탑승 후보와 시설을 관리한다.
- `detect/engine/`은 [모델 내보내기](../analysis/export_model.py)에서 만든 스키마 v2의 [모델 파일](../app/src/main/assets/model_export.json)을 읽는다. 100 Hz 격자에서 0.5초 초과 공백을 결측 처리하고 미래 샘플 없이 2초마다 70개 특징을 계산한다. 로지스틱 회귀와 GBM을 지원한다. 모델을 확정하면 같은 스키마의 파일로 교체한다.
- `DetectionEngineParityTest`는 [참조 벡터](../app/src/test/resources/)의 `java_reference_vectors.json`, `raw_stream_reference.json`, `decoding_reference.json`, `gbm_reference_vectors.json`을 이용한다. 특징 허용 오차는 1e-6, 확률은 1e-5다. 기존 기기 점검에서 기록한 창당 약 1 ms는 처리 시간이며 실측 탑승 정확도와는 별개다.
- `GeofencingClient`에는 명시적인 가변 PendingIntent를 전달하고 재부팅 후 재등록을 시도한다. 알림 응답은 명시적인 불변 PendingIntent와 `RideConfirmReceiver`의 `goAsync()`로 처리한다. 감지 앱에서 본문을 탭하면 지도 카드를 거쳐 `RideConfirmActivity`에서 수정할 수 있다.

[현장 수집](collection.md) · [기기 진단](diagnostics.md) · [첫 화면](../README.md)
