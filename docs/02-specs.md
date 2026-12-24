# 02. 명세

## 목표
조직 정책으로 Claude Code Remote Control을 쓸 수 없는 환경에서, 폰 하나로 PC 3대(p1/p2/note)의 코딩 에이전트(claude, jcode)에 명령을 보낸다.
Telegram 봇(`knu-academic-chatbot/tg_bot.py`)의 한계를 대체한다.

## Telegram 방식의 문제 (대체 이유)
- 이전 세션을 불러오기 어렵고, 기본 동작이 새 세션으로 가는 경우가 잦다
- 메시지를 보낼 때마다 프로젝트를 골라야 한다
- `/` 명령을 쓸 수 없다
- 워크트리·프로젝트를 여러 개 병렬로 돌리려면 봇이 그 수만큼 필요하다 (예: 6개)

## 구조

```
폰 브라우저(PWA) ──Tailscale──► Hub (PC 1대) ──HTTP + 토큰──► worker (PC마다, :8090)
                                                         └ claude -p ... / jcode run ...
```

- **worker**: `knu-academic-chatbot/worker.py`를 옮겨 쓴다. PC마다 1개, 에이전트를 실제로 실행한다.
- **Hub**: 폰 화면을 제공하고, 선택 상태(PC → 프로젝트 → 워크트리 → 세션 → 에이전트)를 파일로 저장한다. Telegram 봇의 `state`를 대체한다.
- **폰**: PWA 채팅 화면. 입력은 기본 textarea(한글 조합 문제 회피)이고, 다 쓴 문장을 한 번에 전송한다.

## 실행 방식: headless (결정)
- 터미널 원격 표시(PTY + xterm.js)는 쓰지 않는다. 모바일 한글 입력이 불안정하고, 필요한 건 세션·프로젝트 선택이기 때문이다.
- 대화형 화면용 기본 `/` 명령은 Hub가 대신 처리한다. `/new`, `/resume`(세션 선택), PC·프로젝트 전환이 해당된다. `/model`은 claude에만 `--model`로 전달한다.
- 그 외 `/` 텍스트는 에이전트에 그대로 넘긴다. jcode는 `/compact` 등을 일반 텍스트로 받으므로 화면에서 안내한다.

## 에이전트 선택
- 에이전트는 **PC + 프로젝트** 단위로 설정한다. PC 전체에 적용되는 `.env.bot`의 `AGENT`를 대체한다.
- 예: note PC의 `knu-academic-chatbot`은 jcode, 나머지는 claude

## 에이전트별 차이

| | claude | jcode (1jehuang/jcode v1.11.7 확인) |
|---|---|---|
| 새 세션 | `claude -p --output-format json`, 프롬프트는 stdin | `jcode run --json -- <프롬프트>` |
| 이어가기 | `--resume <uuid>` 추가 | `--resume <session_id>` 추가 (세션의 원래 작업 폴더에서 실행됨) |
| 세션 ID | 결과의 `session_id`, UUID | 결과의 `session_id`, `session_<동물>_<밀리초>_<16hex>` |
| 세션 목록 | `~/.claude/projects/<경로 인코딩>/*.jsonl` + 데스크톱 앱 제목 | `~/.jcode/sessions/*.json`(`.bak`, `.journal.jsonl` 제외)을 `working_dir`로 거르고 `updated_at` 내림차순, 제목은 `title` |
| 없는 세션 | 오류 → "세션을 찾을 수 없음" | 종료 코드 1, `No session found matching` |
| 프롬프트 길이 | stdin이라 제한 없음 | 인자 전달: 30,000자 초과는 거절 (40,000자에서 WinError 206) |
| 권한 | 프로젝트 설정의 permissions | 승인 단계 없음. `--tools`/`--disabled-tools`로만 제한 가능 |

- 세션 ID는 실행 전에 에이전트별 정규식으로 검사한다. jcode: `^session_[a-z]+_\d+_[0-9a-f]{16}$` (실제 세션 14개로 확인, 파일명 = JSON의 `id`)
- jcode 세션 JSON은 수 MB까지 커진다(확인된 최대 약 3MB). 목록 응답이 느리면 `session-metadata-v1.sqlite3` 사용을 검토한다.

## 동시성
- 같은 세션에 두 실행이 동시에 돌면 한쪽 대화가 기록에서 사라진다 (jcode에서 확인, claude도 같다고 가정).
- worker는 세션 ID별 잠금을 건다. 실행 중이면 바로 "실행 중"을 돌려준다.
- 서로 다른 세션은 동시에 실행해도 된다 (워크트리 병렬 작업).

## 보안
- jcode는 승인 없이 파일 쓰기와 셸 실행까지 하므로, 폰에서 온 명령은 그대로 실행된다고 본다.
- 접속 경로는 Tailscale로만 열고, worker 토큰 인증(`x-token`)을 유지한다.
- 작업 폴더는 프로젝트 루트(`ROOT`) 아래로만 제한한다.
- 명령 주입 방지: claude는 stdin으로, jcode는 `.exe`에 인자 리스트로 넘긴다 (cmd 해석 없음).

## 범위 밖 (지금은 만들지 않음)
- 폰에서 권한을 하나씩 승인하는 기능
- 30,000자를 넘는 프롬프트를 파일로 전달하는 기능
- 폰에서 워크트리 만들기, Wake-on-LAN
- Happy 등 기존 도구 도입 (Remote Control 차단과 무관하게 검토할 수 있지만 보류)
