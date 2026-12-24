# 안드로이드 앱 구현 계획

## 결정사항
- 빌드 버전은 `tunnel-scout`·`dns-switcher`와 같게 맞춘다 (AGP 8.9.3, Gradle 8.11.1, JDK 21). 이 PC에서 이미 빌드되는 조합이다.
- HTTP·JSON 라이브러리를 넣지 않는다. 호출이 7개뿐이라 `HttpURLConnection`과 `org.json`으로 충분하다.
- http는 Tailscale 주소(100.64.0.0/10, `*.ts.net`)에만 허용하고 앱에서 검사한다. network security config는 IP 대역을 지정할 수 없다.
- `POST /jobs`는 자동 재시도하지 않는다. 응답만 유실된 경우 같은 명령이 두 번 실행될 수 있다.
- 계획 작성은 knu-desktop5에서 하기로 했으나, 사용자가 note PC에서 이어서 하라고 해 note에서 썼다.

## 변경 범위
- docs/todo/01-android-app-plan.md, docs/todo/00-todo-list.md (코드 변경 없음)

## 확인한 것
- note PC에서 worker 테스트 62개 통과.
- note PC에서 worker를 127.0.0.1에 임시로 띄워 실제 claude·jcode로 새 세션, 이어가기, `/history`, `/sessions`를 확인했다. jcode는 v1.11.8-dev.
- Tailscale 공개 소스(main)에서 `CONNECT_VPN` 수신기가 외부 앱에 열려 있고 권한 검사가 없음을 확인했다. 화면 없는 `AutomationActivity`도 같은 action을 받는다.

## 리스크
- Tailscale 자동 연결은 소스로만 확인했다. 폰에 설치된 버전과 One UI에서의 동작은 미확인 (계획 Task 1).
- `tunnel-scout`는 연결 진입점이 외부 앱에 닫혀 있어, 복귀 VPN으로 쓰려면 그 앱을 고쳐야 한다.
- 같은 문장을 연달아 보내고 바로 앱을 다시 열면, 기록되기 전 잠깐은 질문이 하나로 보일 수 있다.

## 다음 작업
- 계획 검토 후 Task 1부터 구현
