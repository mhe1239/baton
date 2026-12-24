# 안드로이드 앱 구현 계획 작성

- 할 일: `docs/02-specs.md`(앱 화면, 실행 결과 보관, worker 추가 API, 접속)를 기준으로 `app/`(Kotlin) 구현 계획을 이 폴더에 쓴다.
- 계획 작성은 이 PC(knu-desktop5)에서 하고, 코드 작성·빌드·설치는 노트북의 Claude Code가 한다. 이 PC에는 JDK·Android SDK가 없어 컴파일 확인이 안 된다.
- 폰: Android 16 / One UI 8.5. 다른 VPN(Proton, 사용자가 만든 앱)을 쓴다.
- worker API 형태는 `worker/worker.py`와 `worker/tests/test_jobs.py`, `test_worktrees.py`, `test_history.py`가 기준이다.
- "메인 노트북" = note PC (사용자 확인). 빌드·jcode 확인·폰 설치 모두 note에서 한다.
- 노트북에서 할 실기 확인: worker 실제 jcode 실행(`/jobs`), Tailscale `CONNECT_VPN` intent 동작(안 되면 Funnel 2안).
