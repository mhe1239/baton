# note PC에 worker 설치

## 결정사항
- 로그인할 때 시작하는 작업 `baton-worker`로 worker를 상시 실행한다 (사용자 결정). 옛 작업 `knu-worker`는 지우지 않고 사용 안 함으로 바꿨다.
- 기본 에이전트는 `jcode`, 폴더 범위는 기본값이다. 옛 worker와 같아 Telegram 봇의 동작이 바뀌지 않는다.
- 옛 스크립트의 자동 `git pull`은 넣지 않았다. 요청에 없고, 확인하지 않은 코드가 로그인만으로 실행되기 때문이다.

## 변경 범위
- `worker/start.ps1` 추가, `.gitignore`에 `worker/logs/`
- `worker/tests/conftest.py`: `AGENT`를 `claude`로 고정. `.env.bot`에 `AGENT=jcode`가 생기자 테스트 12개가 실패했다.
- `docs/01`, `docs/02`, `docs/03`(다른 PC에 옮길 설치 순서와 되돌리기)

## 검증
- pytest 67개 통과.
- 작업으로 뜬 worker가 Tailscale 주소에서만 LISTEN. 토큰이 없거나 틀리면 403, 127.0.0.1은 연결 안 됨.
- worker를 강제 종료하면 12초 뒤 다시 떴다.
- 작업을 중지해도 worker가 남아 재시작이 실패하는 결함을 찾아 고쳤다. 고친 뒤 중지·시작 2번 모두 4초 만에 새 worker가 떴다.
- S23: 틀린 토큰으로 임시 PC를 등록하니 worker에 폰의 403이 찍혔다. 임시 PC는 지우고 VPN은 Proton으로 되돌렸다.

## 리스크
- 로그인 전에는 연결되지 않는다.
- worker를 다시 시작하면 실행 중 job을 잃는다.
- 옛 `scripts/worker.ps1`을 직접 실행하면 `uvicorn worker:app`을 모두 끄므로 새 worker도 꺼지고, 두 worker가 8090을 다툰다.

## 미확인
- 실제 재부팅·로그인 뒤 자동 시작, Tailscale이 늦게 붙거나 실행 중 끊겼을 때
- 실제 토큰으로 앱의 프로젝트 목록 (토큰 값을 읽지 않았다)
- Telegram 봇 연결, 방화벽 규칙이 꼭 필요한지

## 다음 작업
- 앱에 note를 실제 토큰으로 추가, 이어서 rag PC 설치
