# 01. 폴더 구조

2단계(worker 확장, 안드로이드 앱)까지 구현됐다.

```
baton/
├─ AGENTS.md, CLAUDE.md   작업 규약
├─ worker/                PC마다 실행하는 FastAPI 서버 (:8090)
│  ├─ worker.py           /ls /projects /worktrees /sessions /history /run /jobs, claude·jcode 실행
│  ├─ start.ps1           Windows 자동 시작 (로그온 작업 등록, 재시작). 로그는 worker/logs/
│  ├─ requirements.txt
│  └─ tests/              pytest (conftest가 ROOT·jcode 폴더를 tmp로 격리)
├─ app/                   안드로이드 앱 (Kotlin, Compose). Gradle 루트이고 모듈은 app/app/
│  └─ app/src/
│     ├─ main/java/io/github/mhe1239/baton/
│     │  ├─ MainActivity.kt, Screens.kt   화면
│     │  ├─ BatonViewModel.kt             화면 상태, 전송, job 조회
│     │  ├─ State.kt, Store.kt            저장할 상태와 저장소 (토큰은 암호화)
│     │  ├─ WorkerApi.kt, Models.kt       worker 호출과 자료형
│     │  └─ Address.kt, VpnSwitch.kt      주소 검사, Tailscale 전환
│     └─ test/                            JVM 단위 테스트
├─ loop/                  야간 루프: 작업을 하나씩 headless claude로 실행
│  ├─ baton_loop.ps1       작업 목록과 실행, 재시도, 멈추면 Telegram 알림(봇의 .env.bot). 프롬프트·결과·로그는 .superpowers/loop/ (git 제외)
│  ├─ ctx_hook.py          컨텍스트 30%에서 핸드오프를 알리는 hook
│  └─ prompt_template.md   작업 프롬프트 틀
└─ docs/
   ├─ 01-folder-architecture.md   폴더 구조 (이 문서)
   ├─ 02-specs.md                 명세: 구조, 에이전트별 차이, 보안
   ├─ 03-product-plan.md          단계별 계획
   ├─ todo/00-todo-list.md        후속 작업 색인
   └─ reports/                    작업 보고서 (_template.md)
```

Hub는 두지 않는다.
