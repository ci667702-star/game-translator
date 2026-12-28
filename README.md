# game-translator

**게임 화면의 글자를 읽어 한국어 자막으로 띄우는 번역기입니다. Windows와 Android에서 씁니다.**

<p align="center"><img src="docs/android.png" alt="중국어 대사 위에 한국어 자막과 번역 버튼이 떠 있는 Android 화면" width="320"></p>

대사가 나오는 부분을 한 번 드래그해 두면, 대사가 바뀔 때마다 그 위에 번역을 띄웁니다. 자막은 터치와 클릭을 게임으로 통과시킵니다.

## 어떤 걸 쓰면 되나요

| 폴더 | 환경 | 읽는 언어 | 글자 인식 |
|---|---|---|---|
| `game-translator-cn` | Windows | 중국어 간체·번체, 영어 | RapidOCR (함께 설치) |
| `game-translator` | Windows | Windows에 글자 인식이 설치된 언어 | Windows 내장 OCR |
| `game-translator-android` | Android 8.0 이상 | 중국어 간체·번체, 영어 | ML Kit (앱에 포함) |

중국어 게임이면 `game-translator-cn`을, 영어 게임만 하면 더 가벼운 `game-translator`를 권합니다.

## Windows

Python 3.12가 필요합니다.

1. 이 저장소를 받습니다.

   ```powershell
   git clone https://github.com/ci667702-star/game-translator
   ```

2. 쓸 폴더의 `start.bat`을 더블클릭합니다. 처음 실행할 때만 라이브러리를 `%USERPROFILE%\.game-translator`에 설치합니다. `game-translator-cn`은 약 300MB를 차지합니다.
3. 게임을 테두리 없는 창모드로 바꿉니다. 독점 전체화면에서는 자막이 안 보일 수 있습니다.
4. `Alt+Q`를 누르고 대사 부분을 드래그합니다.

| 단축키 | 동작 |
|---|---|
| `Alt+Q` | 번역할 영역 잡기 |
| `Alt+W` | 한 번 번역 |
| `Alt+E` | 자동 번역 켜기/끄기 |
| `Alt+-` / `Alt+=` | 글자 작게 / 크게 |
| `Alt+X` | 종료 |

<p align="center"><img src="docs/windows.png" alt="영역, 번역, 자동, 글자 크기, 언어, 종료 버튼이 한 줄로 있는 Windows 창" width="560"></p>

두 Windows 버전은 단축키가 같으므로 하나만 켜야 합니다.

## Android

[game-translator.apk 받기](https://github.com/ci667702-star/game-translator/releases/latest/download/game-translator.apk)

휴대폰에서 위 파일을 받아 열고, 출처를 알 수 없는 앱 설치를 허용합니다. '다른 앱 위에 표시' 권한이 막혀 있으면 앱 정보의 ⋮ 메뉴에서 **제한된 설정 허용**을 먼저 누릅니다.

1. 앱에서 게임 언어를 고르고 **번역기 켜기**를 누릅니다. '다른 앱 위에 표시'와 화면 공유를 허용합니다.
2. 게임으로 가서 떠 있는 **번역** 버튼을 누릅니다. 처음에는 대사 부분을 드래그하고, 그다음부터는 누를 때마다 번역합니다. 세로 화면과 가로 화면의 영역은 따로 저장합니다.
3. 버튼 아래 **메뉴**에서 자동 번역, 영역, 글자 크기를 바꿉니다.

게임 없이 시험하려면 앱의 **연습해보기**를 누릅니다. 화면 캡처를 막은 게임은 읽을 수 없습니다.

### 직접 빌드하기

JDK 17 이상과 Android SDK 36이 필요합니다. `game-translator-android`를 Android Studio로 열거나, SDK 위치를 `ANDROID_HOME`에 지정하고 아래 명령을 실행합니다.

```powershell
cd game-translator-android
.\gradlew.bat assembleRelease
```

APK는 `%USERPROFILE%\.game-translator\android\app\outputs\apk\release\app-release.apk`에 생깁니다. 빌드한 PC의 디버그 키로 서명하므로, 다른 PC에서 빌드한 APK로 업데이트하려면 기존 앱을 먼저 지워야 합니다.

## 동작 방식

한 번 번역한 자막은 읽을 시간이 지나면 사라지고, 자동 번역의 자막은 대사가 바뀔 때까지 남습니다.

```mermaid
flowchart LR
  A[지정 영역 캡처] --> B{화면이 바뀜?}
  B -->|아니요| A
  B -->|예| C[글자 인식] --> D{대사가 다 나옴?}
  D -->|아니요| A
  D -->|예| E[구글 번역] --> F[자막 표시] --> A
```

Windows 버전은 연속 두 번 같은 글자를 읽어야, Android 앱은 화면이 멈춰야 대사가 다 나왔다고 봅니다. 그래서 한 글자씩 나오는 대사도 끝난 뒤에 번역합니다. 대사 뒤 배경이 계속 움직이면 자막이 늦거나 안 뜰 수 있으며, 이때는 한 번 번역을 씁니다. 화면 비교는 `game-translator-cn`과 Android 앱에만 있습니다.

## 쓰기 전에 확인할 점

- **전송되는 내용:** 글자 인식은 기기 안에서 하지만, 읽은 글자는 번역을 위해 구글로 보냅니다. 채팅이나 개인정보가 나오는 곳은 영역에 넣지 마세요. Android의 ML Kit은 사용 통계도 구글로 보냅니다.
- **번역 서버:** 구글 번역의 비공식 주소를 씁니다. API 키가 필요 없는 대신 예고 없이 막힐 수 있습니다.
- **안티치트:** 게임 파일과 메모리는 건드리지 않고 화면만 읽습니다. 그래도 제재 여부는 게임마다 다르므로 규정을 먼저 확인하세요.
- **테스트 범위:** 가짜 대사창과 Android 에뮬레이터에서 확인했습니다. 실제 게임과 실제 휴대폰에서는 아직 확인하지 않았습니다.
