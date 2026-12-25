# rag PC에 Android 에뮬레이터 설치

목적: 폰을 USB로 연결하지 않고 rag PC의 루프에서 앱 설치, 화면, 기본 동작을 확인한다. 한 대에서 먼저 되는지 보고 넓힌다. 그 PC에서 연 세션이 직접 한다.

대체하지 않는 것: Tailscale·Proton VPN 전환, 삼성 전용 동작(배터리 관리 등), 최종 실기 확인은 S23으로 한다.

## 1. 점검 (설치 전, 읽기만)
PowerShell에서 본다.
- 메모리와 가상화: `Get-CimInstance Win32_OperatingSystem | Select FreePhysicalMemory`, `(Get-CimInstance Win32_ComputerSystem).HypervisorPresent`
- 디스크: `Get-PSDrive C`
- JDK와 SDK: `java -version`, `Test-Path "$env:LOCALAPPDATA\Android\Sdk"` (rag PC 2에는 둘 다 없다고 `docs/03-product-plan.md`에 적혀 있다)
- 챗봇 등 상시 작업이 쓰는 메모리·GPU

남은 메모리 8GB, 디스크 30GB보다 적으면 설치하지 않고 사용자에게 알린다 (어림잡은 여유분이다).

## 2. 설치
1. JDK 21을 설치한다. note PC에서 앱을 빌드한 버전이다.
2. https://developer.android.com/studio 의 "Command line tools only"(Windows)를 받아 `%LOCALAPPDATA%\Android\Sdk\cmdline-tools\latest\`에 푼다 (`latest\bin\sdkmanager.bat`이 있어야 한다).
3. `sdkmanager --licenses`: 약관 동의는 사용자가 한다.
4. 패키지를 설치한다. 이름이 다르면 `sdkmanager --list`에서 찾는다.
   `sdkmanager "platform-tools" "emulator" "platforms;android-36" "build-tools;36.0.0" "system-images;android-36;google_apis;x86_64"`
5. 가속 확인: `& "$env:LOCALAPPDATA\Android\Sdk\emulator\emulator.exe" -accel-check`에 "is installed and usable"이 나와야 한다. 아니면 Windows 기능 "Windows Hypervisor Platform"이 필요하다. 관리자 권한과 재부팅이 필요할 수 있고 재부팅하면 상시 작업이 끊기므로 사용자에게 먼저 묻는다.
6. AVD를 만든다: `avdmanager create avd -n baton -k "system-images;android-36;google_apis;x86_64"`

## 3. 실행과 확인
1. `emulator -avd baton -no-window -no-audio`를 백그라운드로 띄운다. 끝나면 `adb -s emulator-5554 emu kill`로 끈다.
2. `adb devices`에 `emulator-5554`가 나오고 `adb -s emulator-5554 shell getprop sys.boot_completed`가 `1`이 될 때까지 기다린다. S23과 섞이지 않게 adb에는 늘 `-s`를 붙인다.
3. `app/local.properties`에 `sdk.dir`을 적고 (커밋하지 않는다) `app/`에서 `.\gradlew.bat testDebugUnitTest assembleDebug`를 돌린다.
4. `adb -s emulator-5554 install -r app\build\outputs\apk\debug\app-debug.apk` (`app/`에서)
5. 앱(`io.github.mhe1239.baton`)을 열어 화면을 캡처한다: `adb -s emulator-5554 shell screencap -p /sdcard/s.png` 뒤 `pull`.
6. worker 연결: 앱에 worker의 Tailscale 주소를 등록해 목록이 나오는지 본다. 에뮬레이터가 PC의 Tailscale을 거쳐 닿는지, Tailscale 앱이 없을 때 앱이 어떻게 동작하는지는 확인되지 않았다. 토큰은 사용자가 입력하고 캡처나 로그에 남기지 않는다.
7. 에뮬레이터를 켠 채 챗봇 등 상시 작업이 느려지지 않는지 본다.

## 끝나면
- 되면 `docs/03-product-plan.md`의 "빌드·설치·실기 확인은 메인 노트북"을 고치고, 보고서를 쓴 뒤 이 파일을 지운다.
- 안 되면 까닭을 이 파일에 적는다. 대안은 S23 무선 디버깅이다 (폰에서 켜고 `adb pair`로 한 번 페어링, 같은 Wi-Fi).
