# 2단계 worker 확장 구현 계획

> 실행: 코드 작성은 opencode(DeepSeek)에 맡기고 Claude가 리뷰·테스트한다 (전역 CLAUDE.md). 작업마다 체크박스로 진행.

**Goal:** 안드로이드 앱이 worker에 직접 붙을 수 있도록 job 실행, 워크트리, 지난 대화, 세션 미리보기 API를 더한다.
**Architecture:** 모두 `worker/worker.py` 한 파일에 기존 방식대로 추가한다. job은 스레드 + 메모리 dict. 기존 `/run`은 그대로 둔다.
**Tech Stack:** Python 3.12, FastAPI, pytest (`worker/` 에서 `..\.venv\Scripts\python -m pytest`)
**Spec:** `docs/02-specs.md` (앱 화면, 실행 결과 보관, worker 추가 API)
**앱 계획은 이 작업이 끝난 뒤 따로 쓴다** (빌드는 노트북에서 하므로 분리).

## Global Constraints
- 모든 새 엔드포인트는 `x-token` 헤더 검사, 틀리면 403 (기존과 같음)
- 작업 폴더(`cwd`)는 `inside_root`를 통과해야 한다
- 세션 ID는 `SID_RE`/`JCODE_SID_RE` `fullmatch`로 검사한다
- 새 의존성 추가 금지
- jcode 세션 메시지 형식은 미확인: jcode의 미리보기·지난 대화는 note PC 확인 뒤 Task 5에서 한다

## Review Focus
- 같은 세션에 `/jobs`를 두 번 보내면 두 번째는 즉시 `busy` (잠금은 job 끝날 때 풀림)
- job 실행 중 예외가 나도 잠금이 풀리고 job은 `done` + `ok: false`
- `/history`에 `ROOT` 밖 cwd나 잘못된 세션 ID → 빈 결과, 파일을 읽지 않음
- 워크트리의 `.git` 파일이 깨졌거나 없는 경로를 가리켜도 `/projects`가 죽지 않음
- 세션 파일에 tool_result만 있는 user 줄, `<`로 시작하는 시스템 삽입문은 대화로 세지 않음

---

### Task 1: job 실행 (`POST /jobs`, `GET /jobs/{id}`)

**Files:** Modify `worker/worker.py` (`run_claude` 주변), Test `worker/tests/test_jobs.py`

**Interfaces:**
- `_acquire(task: Task, agent: str, work_dir: str) -> tuple[Task, list, dict | None]`: `run_claude`의 잠금·최근 세션 치환 부분을 그대로 뽑은 것. 세 번째 값이 None이 아니면 그 dict(busy 응답)를 돌려줘야 함. `run_claude`도 이걸 쓰도록 바꾼다.
- `_jobs: dict[str, dict]` — `{"status": "running"|"done", "result": dict | None}`
- `POST /jobs` (body `Task`) → `{"ok": True, "job_id": str}` 또는 busy/ROOT 밖 응답 (`/run`과 같은 형태)
- `GET /jobs/{job_id}` → `{"status": ..., "result": ...}`, 없으면 404
- job_id는 `uuid4().hex`. 스레드(`daemon=True`)에서 `_run` 실행, `finally`에서 잠금 해제.
- shortcut: `_jobs`는 최근 200개만 유지(오래된 done부터 삭제), worker 재시작 시 사라짐

- [ ] 테스트 작성: `test_job_runs_and_returns_result` (가짜 `_run`이 Event로 대기 → GET이 `running`, 풀면 `done`, result가 `_run` 반환값), `test_job_same_session_busy` (첫 job 실행 중 같은 session_id로 POST → `busy: True`, 첫 job 끝난 뒤 다시 POST → `job_id`), `test_job_exception_releases_lock` (가짜 `_run`이 예외 → `done`, `result["ok"] is False`, 이어서 같은 세션 POST 성공), `test_job_outside_root` (`ok: False`, `job_id` 없음), `test_job_unknown_id_404`, `test_jobs_bad_token_403`
- [ ] 실패 확인: `python -m pytest tests/test_jobs.py -v` → FAIL
- [ ] 구현
- [ ] 통과 확인: `python -m pytest -v` → 기존 31개 + 새 테스트 모두 PASS
- [ ] 커밋 `feat: add async job endpoints to worker`

### Task 2: 워크트리 (`POST /worktrees`, `/projects` 묶기)

**Files:** Modify `worker/worker.py` (`list_projects`, 새 함수), Test `worker/tests/test_worktrees.py`

**Interfaces:**
- `main_repo(path: str) -> str`: `path/.git`이 폴더면 path, 파일이면 `gitdir: <X>/.git/worktrees/<name>`에서 `<X>`. 읽기 실패·형식 불일치면 path 그대로. git 실행 없이 파일만 읽는다.
- `list_worktrees(cwd: str) -> list[dict]`: `git -C <cwd> worktree list --porcelain`을 `run_proc`로 실행(timeout 10). `{"path": str, "branch": str}` (branch는 `refs/heads/` 뗀 값, detached면 `""`). `inside_root`인 것만.
- `POST /worktrees` body `{"cwd": str}` → `{"worktrees": [...]}`. cwd가 ROOT 밖이면 `[]`.
- `list_projects`: 결과 경로를 `main_repo`로 바꾼 뒤 중복 제거. `/projects` 응답에 `"agent": AGENT` 추가.

- [ ] 테스트 작성: `test_main_repo_dir`, `test_main_repo_worktree_file` (`.git` 파일 `gitdir: C:/x/repo/.git/worktrees/wt1` → `C:/x/repo` 경로), `test_main_repo_broken_file` (내용 이상 → 원래 경로), `test_list_projects_groups_worktree` (메인과 워크트리 세션이 둘 다 있어도 메인 1개), `test_list_worktrees_parses_porcelain` (가짜 `run_proc` 출력 2개 + detached 1개, ROOT 밖 1개 → 3개 중 ROOT 안 것만), `test_projects_includes_agent`
- [ ] 실패 확인 → 구현 → 전체 pytest PASS
- [ ] 커밋 `feat: list worktrees and group them under main repo`

### Task 3: 지난 대화 3쌍 (`POST /history`, claude)

**Files:** Modify `worker/worker.py`, Test `worker/tests/test_history.py`

**Interfaces:**
- `claude_history(cwd: str, session_id: str, turns: int = 3) -> list[dict]`: 파일 `PROJECTS_DIR/<인코딩 cwd>/<sid>.jsonl` (인코딩은 `list_sessions`와 같은 `re.sub`). 각 항목 `{"user": str, "assistant": str}`.
  - 사용자 텍스트(문자열 content 또는 text 블록, `<`로 시작하면 제외, tool_result만 있으면 제외)가 새 쌍을 연다.
  - 그 쌍의 `assistant`는 다음 사용자 텍스트 전까지 나온 assistant text 블록 중 **마지막** 것.
  - 각 텍스트는 4,000자에서 자른다 (앱이 [더보기]로 접음). 마지막 `turns`개를 오래된 순으로.
- `POST /history` body `{"cwd": str, "session_id": str, "agent": "claude"|"jcode"|None}` → `{"turns": [...]}`. ROOT 밖 cwd, ID 정규식 불일치, 파일 없음 → `[]`. jcode는 Task 5 전까지 `[]`.

- [ ] 테스트 작성: `test_history_last_three_pairs` (5쌍 중 마지막 3쌍, 순서), `test_history_takes_last_assistant_text` (한 쌍에 assistant 텍스트 2개 + tool_use → 마지막 텍스트), `test_history_skips_system_and_tool_result`, `test_history_truncates_4000`, `test_history_rejects_bad_id_and_outside_root`, `test_history_missing_file_empty`
- [ ] 실패 확인 → 구현 → 전체 pytest PASS
- [ ] 커밋 `feat: add session history endpoint for claude`

### Task 4: 세션 미리보기와 개수 (`/sessions`)

**Files:** Modify `worker/worker.py` (`SessionsReq`, `_session_info`), Test `worker/tests/test_worker.py`에 추가

**Interfaces:**
- `SessionsReq.limit: int = 10` (1~50으로 제한) → `list_sessions`/`list_jcode_sessions`에 전달
- claude 세션 항목에 `"preview": str` 추가: 파일의 마지막 사용자 텍스트 또는 assistant 텍스트 중 나중 것, 줄바꿈→공백, 80자. Task 3의 텍스트 추출 함수를 재사용. jcode 항목은 `"preview": ""` (Task 5에서 채움)

- [ ] 테스트 작성: `test_sessions_limit` (세션 5개, limit 3 → 3개), `test_session_preview_last_text`, 기존 `/sessions` 테스트가 깨지지 않는지
- [ ] 실패 확인 → 구현 → 전체 pytest PASS
- [ ] 커밋 `feat: add session preview and limit`

### Task 5: jcode 지난 대화·미리보기 (note PC에서 형식 확인 후)

- [ ] note PC에서 `~/.jcode/sessions/*.json` 하나의 메시지 구조(키 이름, 역할, 도구 호출 표현)를 확인해 `docs/02-specs.md` 에이전트별 차이 표에 적는다
- [ ] 확인된 형식으로 Task 3·4와 같은 규칙의 테스트 작성 → `jcode_history` 구현, `/history`·미리보기 연결 → 전체 pytest PASS
- [ ] 커밋 `feat: add jcode history and preview`
