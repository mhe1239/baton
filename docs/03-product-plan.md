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
- 개발은 이 PC(knu-desktop5), 빌드·설치·실기 확인은 메인 노트북 (이 PC에는 JDK·Android SDK가 없음)
  - 흐름: 이 PC에서 커밋 → push(매번 사용자 허락) → 노트북에서 pull → 노트북의 Claude Code가 빌드·설치·오류 수정 → push → 이 PC에서 pull
  - 노트북에 JDK·Android SDK가 있어야 한다
- jcode 세션 메시지 형식은 note PC에서 확인한다

## 3단계: 전환
- PC 3대에 worker를, 폰에 앱을 설치한 뒤 Telegram 봇 사용을 중단한다
