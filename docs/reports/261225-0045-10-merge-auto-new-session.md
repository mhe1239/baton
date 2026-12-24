# auto-new-session 병합과 note PC 반영

## 결정사항
- 보고서 번호 08이 겹쳐 시각이 늦은 note worker 설치 보고서를 09로 바꿨다.
- 폰에 note가 등록돼 있지 않아 대신 등록하지 않았다. 토큰은 사용자가 입력한다.

## 변경 범위
- `auto-new-session`을 `main`에 병합(충돌 없음)
- `docs/03-product-plan.md`의 진행 상태
- note PC의 worker 재시작, S23에 debug APK 덮어 설치(앱 데이터 유지)

## 검증
- 병합한 코드: worker pytest 90개, 앱 `testDebugUnitTest` 91개, `assembleDebug`(JDK 21) 통과
- worker: 재시작 전 실행 중인 에이전트 프로세스 없음. 새 프로세스가 Tailscale 주소에서만 LISTEN, 토큰 없는 `/projects`와 `/jobs`는 403, 127.0.0.1은 연결 안 됨
- S23: 설치와 앱 실행 확인. PC 목록은 비어 있다. 확인 뒤 Proton VPN으로 되돌렸다.

## 리스크
- 미확인: 실제 토큰으로 앱의 프로젝트 목록, 상시 worker에서 실제로 30%를 넘은 세션

## 다음 작업
- 앱에 note를 실제 토큰으로 추가, 이어서 rag PC 설치
