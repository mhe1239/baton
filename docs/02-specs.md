# 02. 명세

## 목표
조직 정책으로 Claude Code Remote Control을 쓸 수 없는 환경에서, 폰 하나로 PC 3대(p1/p2/note)의 코딩 에이전트(claude, jcode)에 명령을 보낸다.
Telegram 봇(`knu-academic-chatbot/tg_bot.py`)의 한계를 대체한다.

## Telegram 방식의 문제 (대체 이유)
- 이전 세션을 불러오기 어렵고, 기본 동작이 새 세션으로 가는 경우가 잦다
- 메시지를 보낼 때마다 프로젝트를 골라야 한다
- `/` 명령을 쓸 수 없다
- 워크트리·프로젝트를 여러 개 병렬로 돌리려면 봇이 그 수만큼 필요하다 (예: 6개)

## 구조 (2단계에서 변경: Hub 없음)

```
폰 앱(Android, Kotlin) ──Tailscale, HTTP + x-token──► worker (PC마다, :8090)
                                                     └ claude -p ... / jcode run ...
```

- **worker**: `knu-academic-chatbot/worker.py`를 옮겨 쓴다. PC마다 1개, 에이전트를 실제로 실행한다. 실행 결과를 작업(job)으로 보관한다.
- **앱**: 원래 계획의 Hub 역할(선택 상태 저장, 에이전트 매핑)을 앱 안에서 한다. 앱이 PC별 worker에 직접 붙는다.
- Hub를 두지 않은 이유: 서버가 하나 줄고, Hub PC가 꺼져 있어도 다른 PC를 쓸 수 있다. 대신 Funnel 경로(아래 접속)로 바꾸면 worker 3대를 모두 공개해야 한다.
- 웹앱(PWA) 대신 네이티브 앱을 고른 이유: 앱이 Tailscale VPN을 직접 켤 수 있다 (아래 접속).

## 실행 방식: headless (결정)
- 터미널 원격 표시(PTY + xterm.js)는 쓰지 않는다. 모바일 한글 입력이 불안정하고, 필요한 건 세션·프로젝트 선택이기 때문이다.
- PC·프로젝트·워크트리·세션 선택과 새 세션은 앱 화면에서 탭으로 한다. `/new`, `/resume` 같은 명령은 없다.
- 입력창의 `/` 텍스트는 에이전트에 그대로 넘긴다. jcode는 `/compact` 등을 일반 텍스트로 받는다.

## 앱 화면
- 흐름: PC 탭 → 프로젝트(최근순, 스크롤) → 워크트리(2개 이상일 때만) → 세션 → 채팅
- 상단에 현재 대상 표시: `note / knu-academic-chatbot / jcode / 학사일정 크롤러`
- 세션 화면: `+ 새 세션`과 최근 세션 3개(제목, 시간, 마지막 메시지 미리보기)
- 채팅 화면: 위에 지난 대화 3쌍(사용자 질문 + 에이전트 최종 답). 도구 호출 등 중간 기록은 뺀다. 긴 답은 앞부분만 보이고 [더보기]로 펼친다. 그 아래로 새 대화가 쌓인다.
- 입력은 여러 줄 입력창, 다 쓴 문장을 한 번에 전송한다. 쓰던 문장은 채팅마다 따로 보관하고, 전송이 받아들여지면 지운다.
- 선택 상태(마지막 PC·프로젝트·세션)와 에이전트 매핑은 앱에 저장해 재시작해도 유지한다.
- 설정: PC 목록(이름, Tailscale 주소, 토큰). 토큰은 암호화 저장소에 둔다.

## 실행 결과 보관 (job)
- 폰 앱은 백그라운드로 가면 연결이 끊기므로, 최대 30분 걸리는 `/run`을 동기로 기다리지 않는다.
- worker: `POST /jobs`는 잠금 검사 후 바로 `job_id`를 돌려주고 백그라운드에서 실행한다. `/jobs/{id}`로 상태(`running`|`done`)와 결과를 준다.
- 앱: 채팅 화면이 열려 있는 동안 진행 중 job을 주기적으로 조회한다. 앱을 다시 열면 진행 중 job을 다시 조회한다.
- job은 worker 메모리에만 둔다. worker가 재시작돼 job을 잃어도 대화는 세션 기록에 남으므로 지난 대화 3쌍으로 볼 수 있다.

## worker 상시 실행 (Windows)
- `worker/start.ps1`을 로그온 작업 `baton-worker`(일반 권한)로 돌린다. Tailscale 주소가 생길 때까지 기다렸다가 그 주소의 8090에만 연다. worker가 끝나면 10초 뒤 다시 띄운다.
- 로그온 방식이라 PC를 켜고 로그인하기 전에는 연결되지 않는다.
- 작업을 중지해도 worker 프로세스는 남는다. 다음 시작 때 같은 venv로 띄운 이전 worker를 끄고 새로 띄운다.
- 코드를 자동으로 pull하지 않는다. 새 코드를 받은 뒤 작업을 다시 시작해야 적용된다. 다시 시작하면 실행 중 job을 잃는다.

## worker 추가 API (2단계)
- `POST /jobs`: `/run`과 같은 요청을 job으로 실행한다. 잠금에 걸리면 바로 `busy`를 돌려준다. 잠금은 job이 끝날 때 푼다. 응답의 `after`는 실행 직전 그 세션의 마지막 질문 ID다 (새 세션이거나 모르면 빈 값).
- `GET /jobs/{id}`: job 상태와 결과.
- 기존 동기 `/run`은 Telegram 봇이 3단계까지 쓰므로 그대로 둔다.
- `/worktrees`: 프로젝트 폴더에서 `git worktree list --porcelain`. `ROOT` 안의 워크트리만 돌려준다 (`/run`이 `ROOT` 밖을 거절하므로).
- `/projects`: 워크트리는 메인 저장소 하나로 묶어 돌려준다 (워크트리가 프로젝트 목록에 따로 뜨지 않게). 세션이 한 번도 없는 폴더는 지금처럼 나오지 않는다.
- `/history`: 세션 하나의 지난 대화 마지막 3쌍. claude는 jsonl의 `user`/`assistant` 텍스트 블록, jcode는 세션 JSON의 `messages` (위 표). 답은 assistant 메시지의 마지막 text 블록. 각 쌍의 `id`는 질문의 기록 ID다 (claude는 줄의 `uuid`, jcode는 메시지의 `id`, 없으면 빈 값). claude에서 Claude Code가 넣은 글(`isMeta`, `isCompactSummary`, `<system-reminder>` 등)은 질문이 아니다. 스킬 명령은 `/이름 인자`로, 붙여넣은 글은 태그를 빼고 보인다.
- 앱은 `after`를 진행 중 job과 함께 저장한다. 기록의 마지막 질문이 보낸 문장과 같아도 ID가 `after`와 같으면 이전 질문으로 본다. ID를 모르면 문장만 비교한다.
- `/sessions`: 항목에 마지막 메시지 미리보기를 더한다. 앱은 `limit=3`으로 부른다.

## 컨텍스트 30%에서 새 세션으로 잇기
- `POST /jobs`에만 있다. `/run`은 그대로다.
- 기존 세션으로 온 job이면 실행 전에 그 세션의 현재 컨텍스트 토큰을 기록에서 읽는다. 마지막 assistant 사용량의 `input_tokens + cache_read_input_tokens + cache_creation_input_tokens`다 (claude는 `message.usage`, `isSidechain` 줄 제외. jcode는 `token_usage`이고, 세션 JSON에 아직 합쳐지지 않은 `.journal.jsonl`의 `append_messages`까지 본다. 저널이 없거나 깨졌으면 세션 JSON만 쓴다. `/history`와 `/sessions`는 저널을 읽지 않는다). claude의 `compact_boundary` 뒤에 새 사용량이 없거나 기록을 읽지 못하면 0으로 본다.
- 기준 창의 30% 이상이면 기존 세션에 인계 요약을 요청하고, `new` 세션에 `원래 프롬프트 + 구분 표시 + 요약`을 보낸다. job 결과의 `session_id`는 새 세션이다.
- 기준 창은 400,000 토큰이고 환경 변수 `CONTEXT_WINDOW`로 바꾼다. `claude -p`는 1,000,000이라고 알리지만, 사용자의 상태줄 값(약 235k에 58%)은 400k와 맞는다.
- 다음 경우에는 기존 세션에서 그대로 실행한다: 요약이 실패하거나 비었을 때, jcode에서 합친 길이가 30,000자를 넘을 때, 폴더 잠금을 못 잡았을 때, 프롬프트가 `/`로 시작할 때(`/compact` 같은 명령은 그 세션에서 실행돼야 하고 요약이 인자로 붙으면 안 된다).
- 새 세션 실행이 실패하면 다시 실행하지 않고 실패를 돌려준다 (같은 명령이 두 번 실행되지 않게).
- `/history`의 질문, `/sessions`의 제목과 미리보기에서는 구분 표시부터 뒤를 잘라낸다.
- 앱: 결과의 `session_id`로 채팅을 옮기고 "컨텍스트가 30%를 넘어 새 세션에서 이어 갑니다"를 띄운다.
- job을 잃으면 기존 세션 기록의 마지막 질문이 인계 요청으로 보일 수 있다. 앱은 보낸 문장을 그 아래에 남긴다.

## 접속
- 1안: Tailscale. 앱이 화면에 올라오면 Tailscale 앱에 `com.tailscale.ipn.CONNECT_VPN` broadcast(대상 `com.tailscale.ipn/.IPNReceiver`)를 보낸다. 안드로이드는 VPN을 하나만 켜므로 쓰던 VPN은 끊긴다.
  - 사용자가 직접 만든 VPN 앱: baton 앱이 내려갈 때 그 앱에 다시 켜는 broadcast를 보낸다 (action은 설정에서 입력, 그 앱에 수신 기능이 있어야 함).
  - Proton VPN: 공개된 자동화 방법이 없어 사용자가 직접 다시 켠다.
  - 실기 확인(S23, One UI 8.5, Tailscale 1.106.7, adb로 전송): broadcast만으로 4초 안에 연결된다. Tailscale을 강제 종료한 뒤에도 `FLAG_INCLUDE_STOPPED_PACKAGES`를 붙이면 연결된다. `DISCONNECT_VPN`도 동작한다. Proton VPN이 켜진 상태에서도 약 5초 안에 전환된다.
  - Tailscale에서 앱 분할 터널링으로 고른 앱만 VPN을 쓰게 해 뒀다면 baton을 목록에 추가해야 한다. 없으면 VPN이 켜져 있어도 PC에 닿지 못한다.
  - 이 intent는 공식 문서에 없다. Tailscale 업데이트로 동작하지 않게 되면 2안으로 간다.
- 2안: Tailscale Funnel로 worker를 공개하고 x-token(256비트 무작위)만으로 막는다. 인증 실패 반복 시 잠시 차단한다.
- Tailscale 주소는 http로 접속한다 (앱에서 해당 주소에 cleartext 허용).
  - 토큰이 평문이므로 앱의 현재 네트워크가 Tailscale(VPN이면서 자기 주소가 100.64.0.0/10)일 때만 보내고, 연결을 그 네트워크에 묶는다. 아니면 아무것도 보내지 않는다. 같은 대역을 쓰는 다른 VPN은 구분하지 못한다. https 주소는 검사하지 않는다.

## 에이전트별 차이

| | claude | jcode (1jehuang/jcode v1.11.7 확인) |
|---|---|---|
| 새 세션 | `claude -p --output-format json`, 프롬프트는 stdin | `jcode run --json -- <프롬프트>` |
| 이어가기 | `--resume <uuid>` 추가 | `--resume <session_id>` 추가 (세션의 원래 작업 폴더에서 실행됨) |
| 세션 ID | 결과의 `session_id`, UUID | 결과의 `session_id`, `session_<동물>_<밀리초>_<16hex>` |
| 세션 목록 | `~/.claude/projects/<경로 인코딩>/*.jsonl` + 데스크톱 앱 제목 | `~/.jcode/sessions/*.json`(`.bak`, `.journal.jsonl` 제외)을 `working_dir`로 거르고 `updated_at` 내림차순, 제목은 `title` |
| 없는 세션 | 오류 → "세션을 찾을 수 없음" | 종료 코드 1, `No session found matching` |
| 프롬프트 길이 | stdin이라 제한 없음 | 인자 전달: 30,000자 초과는 거절 (40,000자에서 WinError 206) |
| 지난 대화 | jsonl의 `user`/`assistant` 줄 | 세션 JSON `messages[]` (`role`, `content` 블록). `display_role: "system"`과 `tool_result`가 든 user 메시지는 사람 입력이 아님 |
| 권한 | 프로젝트 설정의 permissions | 승인 단계 없음. `--tools`/`--disabled-tools`로만 제한 가능 |

- 세션 ID는 실행 전에 에이전트별 정규식으로 검사한다. jcode: `^session_[a-z]+_\d+_[0-9a-f]{16}$` (실제 세션 14개로 확인, 파일명 = JSON의 `id`)
- jcode 세션 JSON은 수 MB까지 커진다(확인된 최대 약 3MB). 목록 응답이 느리면 `session-metadata-v1.sqlite3` 사용을 검토한다.

## 동시성
- 같은 세션에 두 실행이 동시에 돌면 한쪽 대화가 기록에서 사라진다 (jcode에서 확인, claude도 같다고 가정).
- worker는 `에이전트:세션 ID`별 잠금을 건다. 실행 중이면 바로 `{"ok": false, "busy": true, "output": "이 세션은 이미 실행 중입니다"}`를 돌려준다. 세션 ID가 없는 요청은 그 폴더의 최근 세션 ID로 바꾼 뒤 잠근다.
- 세션 ID가 없거나 `new`인 요청은 실행 동안 `에이전트:폴더` 잠금도 잡는다. `new`가 만드는 세션을 뒤따른 "최근 세션" 요청이 동시에 이어받는 것을 막는다 (`"이 폴더에서 이미 실행 중입니다"`).
- 시간 초과(30분) 때는 프로세스 트리 전체를 종료한다 (`taskkill /T /F`). `claude.CMD` → node 자식이 남아 세션을 계속 쓰지 않게 하기 위해서다.
- 잠금은 worker 프로세스 메모리에만 있다. uvicorn은 worker 1개로 띄운다. PC 앞에서 같은 세션을 직접 여는 경우는 막지 못한다.
- 30%를 넘어 새 세션으로 잇는 job은 기존 세션 잠금에 더해 폴더 잠금도 끝날 때까지 잡는다.
- 서로 다른 세션은 동시에 실행해도 된다 (워크트리 병렬 작업).

## 보안
- jcode는 승인 없이 파일 쓰기와 셸 실행까지 하므로, 폰에서 온 명령은 그대로 실행된다고 본다.
- 접속 경로는 Tailscale로만 열고(2안이면 Funnel), worker 토큰 인증(`x-token`)을 유지한다.
- 작업 폴더는 `ROOT` 아래로만 제한한다 (`/run`, `/ls`). `ROOT`는 환경 변수 `PROJECTS_ROOT`, 없으면 baton 저장소가 있는 폴더다. jcode `--resume`은 세션의 원래 폴더에서 실행되므로 이 제한을 받지 않는다.
- 명령 주입 방지: claude는 stdin으로, jcode는 `.exe`에 인자 리스트로 넘긴다. `which("jcode")`가 `.exe`가 아니면(.cmd/.bat shim) 거절한다. 세션 ID는 `fullmatch`로 검사한다 (끝의 `\n` 차단).
- `ROOT` 제한은 실수 방지용이지 보안 경계가 아니다. jcode는 프롬프트로 어떤 셸 명령이든 실행할 수 있다. 실제 경계는 토큰과 Tailscale이다.

## 범위 밖 (지금은 만들지 않음)
- 폰에서 권한을 하나씩 승인하는 기능
- 작업 완료 푸시 알림 (앱이 열려 있을 때만 결과를 갱신한다)
- `/model` 등 모델 선택
- 지난 대화 전체 보기 (최근 3쌍만)
- 30,000자를 넘는 프롬프트를 파일로 전달하는 기능
- 폰에서 워크트리 만들기, Wake-on-LAN
- Happy 등 기존 도구 도입 (Remote Control 차단과 무관하게 검토할 수 있지만 보류)
