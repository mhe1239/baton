# 안드로이드 앱 검증 문제 수정

## 결정사항
- 모든 POST에 `content-type: application/json`을 붙인다. 테스트의 가짜 서버도 이 헤더가 없으면 실제 worker처럼 422를 준다.
- 새 세션의 전송 불명은 세션 목록에서 확인하도록 안내한다. 세션 ID를 모르므로 새로고침으로는 확인할 수 없다.
- 쓰던 문장은 채팅별로 `SavedState.drafts`에 둔다. 설정이나 다른 채팅에 다녀와도 남고, 앱이 화면에서 내려갈 때 디스크에 쓴다.
- 목록 조회는 8번 또는 15초 중 먼저 닿는 쪽에서 포기한다. 응답이 느린 실패는 약 1분에서 약 19초로 줄어든다 (계산값).
- 채팅 제목에는 세션 이름만 두고, 그 아래 한 줄에 PC·프로젝트·에이전트를 표시한다.
- job을 잃었을 때 기록에 없는 질문은 답 없이 화면에 남긴다.
- PC의 주소가 같고 이름만 바뀌면 이름 변경으로 보고 진행 중 job, 마지막 채팅, 에이전트 선택, 쓰던 문장을 옮긴다. 이름과 주소를 한 번에 바꾸면 다른 PC로 본다.
- 다른 화면으로 옮긴 뒤 뜨는 전송 실패 문구에는 세션 이름을 붙인다.
- http 요청은 현재 네트워크가 Tailscale일 때만 그 네트워크에 묶어 보낸다 (사용자가 방법을 골랐다). `ACCESS_NETWORK_STATE` 권한을 추가했다. `tailscale serve`(https)는 PC 3대를 모두 설정해야 해서 고르지 않았다.

## 변경 범위
- `app/`의 WorkerApi, BatonViewModel, State, Screens, Address, VpnSwitch, MainActivity, 매니페스트와 테스트, `docs/02-specs.md`, `docs/todo/`

## 검증
- `testDebugUnitTest assembleDebug` 통과. 새 테스트는 고치기 전에 실패하는 것을 확인했다.
- 화면 코드(입력창 연결, 제목 줄)와 네트워크 조회(`openViaTailscale`)는 단위 테스트가 없다. 실기 미확인.

## 리스크
- Tailscale 네트워크 판별이 폰에서 맞지 않으면 모든 http 요청이 막힌다. 실기 확인이 먼저다.
- 100.64.0.0/10을 쓰는 다른 VPN은 Tailscale로 잘못 볼 수 있다.

## 다음 작업
- 실기 재검증, `docs/todo/02-repeated-prompt.md`
