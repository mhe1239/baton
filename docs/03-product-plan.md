# 03. 제품 계획

## 1단계: worker 이식
- `knu-academic-chatbot/worker.py`를 `worker/`로 옮긴다
- 에이전트를 PC + 프로젝트 단위 설정으로 고른다
- jcode: `/run`에 `--json`, `--resume`을 적용하고 `session_id`를 반환한다. `/sessions`는 세션 JSON을 읽는다
- 세션별 잠금과 jcode 30,000자 제한을 넣는다
- 검증: pytest (기존 `tests/test_worker.py`를 옮겨 와 확장)

## 2단계: Hub + PWA
- 화면 흐름: PC → 프로젝트(최근순) → 워크트리 → 세션 목록(미리보기, 시간) + 새 세션 → 채팅
- 화면 위쪽에 현재 대상 표시: `note / knu-academic-chatbot / jcode / 세션 #2`
- 선택 상태는 파일로 저장한다 (재시작해도 유지)
- Hub가 처리하는 명령: `/new`, `/resume`, 대상 전환

## 3단계: 전환
- PC 3대에 배포한 뒤 Telegram 봇 사용을 중단한다
