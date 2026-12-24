# rag PC 두 대에 worker 설치

순서는 `docs/03-product-plan.md`의 "PC 한 대에 worker 설치하는 순서"를 따른다.

- 먼저: `main`이 푸시돼 있어야 한다 (`worker/start.ps1`이 공개 저장소에 있어야 받을 수 있다).
- rag PC 1: 옛 worker는 응답한다. 원격 실행으로는 그 PC의 권한 검사가 프로세스·예약 작업 조회를 거부해, 그 PC에서 직접 설치한다.
- rag PC 2: Tailscale ping은 되지만 8090이 응답하지 않는다. 까닭은 확인하지 못했다. `knu-worker` 작업의 상태와 `logs\worker-start.log`를 먼저 본다.
- Telegram 봇이 도는 PC에서는 `knu-worker`를 끄기 전에 봇을 따로 시작할 방법을 정한다. 어느 PC에서 도는지는 `tg_bot.py` 프로세스로 확인한다.
