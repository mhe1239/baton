# rag PC 1에 worker 설치

순서는 `docs/03-product-plan.md`의 "PC 한 대에 worker 설치하는 순서"를 따른다.

- `main`은 푸시했다 (2026-12-25). 각 PC에서 pull부터 한다.
- rag PC 1: 옛 worker는 응답한다. 원격 실행으로는 그 PC의 권한 검사가 프로세스·예약 작업 조회를 거부해, 그 PC에서 직접 설치한다.
- rag PC 2: 설치함 (보고서 `261225-1330-15-rag2-worker.md`).
- Telegram 봇은 rag PC 2에서 돌고, `knu-bot` 작업이 띄운다. rag PC 1에는 봇이 없다고 본다 (`tg_bot.py` 프로세스로 확인).
