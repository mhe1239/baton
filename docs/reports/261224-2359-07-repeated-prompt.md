# 같은 문장 반복 표시 수정, 앱 구현 계획 종료

## 결정사항
- 같은 문장을 연달아 보내고 실행 중에 다시 열면 이전 답이 새 답처럼 보이던 문제를, 질문의 기록 ID로 구분해 고쳤다.
- 전송 직전의 마지막 질문 ID는 앱이 아니라 worker가 `POST /jobs` 응답의 `after`로 준다. 앱은 방금 끝난 대화의 기록 ID를 모르고, worker는 세션을 잠근 상태에서 읽으므로 어긋나지 않는다.
- ID를 모르면(이전 worker, ID 없는 기록) 전처럼 문장만 비교한다. 앱과 worker를 따로 업데이트해도 동작한다.
- 앱 구현이 끝나 `docs/todo/01-android-app-plan.md`를 지웠다 (내용은 git 이력에 있다).

## 변경 범위
- `worker/worker.py`: `/history`의 `id`, `/jobs`의 `after`
- `app/`: Models, State, WorkerApi, BatonViewModel
- `docs/01-folder-architecture.md`(`app/` 추가), `docs/02-specs.md`, `docs/todo/`

## 검증
- worker pytest 67개, 앱 `testDebugUnitTest` 87개와 `assembleDebug` 통과. 새 테스트는 고치기 전에 실패하는 것을 확인했다.
- `/history` 응답에 `id`가 늘어 기존 worker 테스트 5개의 기대값에 `id`를 더했다.
- S23 실기: claude와 jcode 각각, 같은 문장을 다시 보내고 실행 중 강제 종료 → 다시 열기 → 새로고침. 이전 질문·답과 새 질문이 따로 보이고, 끝나면 새 답이 새 질문에 붙었다. 전송 2번, `POST /jobs` 2건.

## 리스크
- 전송이 받아들여지기 전 짧은 순간에 새로고침하면 새 질문이 잠시 안 보일 수 있다. 끝나면 새 답과 함께 보인다 (단위 테스트로 확인).

## 다음 작업
- 3단계: PC마다 새 worker 설치 (`docs/03-product-plan.md`)
