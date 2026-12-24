# 01. 폴더 구조

1단계(worker)까지 구현됐다.

```
baton/
├─ AGENTS.md, CLAUDE.md   작업 규약
├─ worker/                PC마다 실행하는 FastAPI 서버 (:8090)
│  ├─ worker.py           /ls /projects /sessions /run, claude·jcode 실행
│  ├─ requirements.txt
│  └─ tests/              pytest (conftest가 ROOT·jcode 폴더를 tmp로 격리)
└─ docs/
   ├─ 01-folder-architecture.md   폴더 구조 (이 문서)
   ├─ 02-specs.md                 명세: 구조, 에이전트별 차이, 보안
   ├─ 03-product-plan.md          단계별 계획
   ├─ todo/00-todo-list.md        후속 작업 색인
   └─ reports/                    작업 보고서 (_template.md)
```

2단계에서 `app/`(안드로이드 앱, Kotlin)을 추가하고 이 문서를 갱신한다. Hub는 두지 않는다.
