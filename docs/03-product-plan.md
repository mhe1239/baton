# 03. 제품 계획

## 1단계: worker 이식
- `knu-academic-chatbot/worker.py`를 `worker/`로 옮긴다
- 에이전트를 PC + 프로젝트 단위 설정으로 고른다
- jcode: `/run`에 `--json`, `--resume`을 적용하고 `session_id`를 반환한다. `/sessions`는 세션 JSON을 읽는다
- 세션별 잠금과 jcode 30,000자 제한을 넣는다
- 검증: pytest (기존 `tests/test_worker.py`를 옮겨 와 확장)

## 2단계: 안드로이드 앱 + worker 확장 (Hub 없음, 02-specs 참고)
- worker: `POST /jobs`·`GET /jobs/{id}`(기존 `/run` 유지), `/worktrees`, `/history`, `/sessions` 미리보기. 검증: pytest
- 앱(`app/`, Kotlin): 설정(PC 목록·토큰), PC → 프로젝트 → 워크트리 → 세션 → 채팅, 에이전트 매핑, 선택 상태 저장, job 조회
- 접속: 앱이 Tailscale `CONNECT_VPN`을 보내는지 실기 확인. 안 되면 Funnel(2안)
- 개발은 이 PC(knu-desktop5), 실기 확인은 메인 노트북. 이 PC에도 JDK 21(`%LOCALAPPDATA%\Programs\jdk21`)과 Android SDK·에뮬레이터(AVD `baton`)가 있어 빌드·설치·화면 확인은 여기서도 한다 (2026-12-25)
  - 흐름: 이 PC에서 커밋 → push(매번 사용자 허락) → 노트북에서 pull → 노트북의 Claude Code가 빌드·설치·오류 수정 → push → 이 PC에서 pull
  - 노트북에 JDK·Android SDK가 있어야 한다
- jcode 세션 메시지 형식은 note PC에서 확인한다

## 3단계: 전환
- PC 3대에 worker를, 폰에 앱을 설치한 뒤 Telegram 봇 사용을 중단한다
- 진행: note 설치함 (2026-12-25, 새 세션 잇기까지 병합한 코드로 실행 중, 앱에 note 등록 전이라 실제 토큰 연결은 미확인). rag PC 2(knu-desktop5) 설치함 (2026-12-25, `knu-worker` 비활성, 봇은 새 로그온 작업 `knu-bot`이 띄운다). rag PC 1은 아직

### PC 한 대에 worker 설치하는 순서 (Windows, PowerShell)
1. `worker/`에서 `python -m venv .venv` 뒤 `.venv\Scripts\python.exe -m pip install -r requirements.txt`
2. `worker/.env.bot`을 만든다: `SECRET_TOKEN`(Telegram 봇을 계속 쓰면 옛 worker와 같은 값), `AGENT`(`claude` 또는 `jcode`). 커밋하지 않는다.
3. 옛 worker가 있으면 `Disable-ScheduledTask knu-worker`. 이미 돌고 있으면 그 worker도 끈다 (같은 8090을 쓴다).
   - Telegram 봇이 도는 PC는 `knu-worker`가 봇도 띄운다. 봇만 띄우는 로그온 작업 `knu-bot`(`cmd /c .venv\Scripts\python.exe tg_bot.py > logs\bot.log 2> logs\bot.err.log`, 작업 폴더는 봇 저장소)을 먼저 등록한다. rag PC 2에 적용함.
4. `powershell -ExecutionPolicy Bypass -File start.ps1 -Install` 뒤 `Start-ScheduledTask baton-worker`
5. 확인: `Get-NetTCPConnection -State Listen -LocalPort 8090`이 Tailscale 주소 하나만 보이고, 토큰 없는 `POST /projects`가 403이다.
6. 폰 앱의 설정에서 PC를 추가한다. 주소는 Tailscale 주소만 쓰면 된다 (포트 기본값 8090).
- 다시 시작: `Stop-ScheduledTask baton-worker; Start-ScheduledTask baton-worker`
- 되돌리기: `Stop-ScheduledTask baton-worker; Disable-ScheduledTask baton-worker; Enable-ScheduledTask knu-worker; Start-ScheduledTask knu-worker` (옛 스크립트가 남은 worker를 끈다)
