# jcode 세션 ID 정규식 확정

## 결정사항
- jcode 세션 ID 정규식: `^session_[a-z]+_\d+_[0-9a-f]{16}$`
- 근거: note PC의 세션 14개 파일명이 모두 일치했고, 파일명과 JSON의 `id`가 같다.
- 세션 목록은 `*.json`만 읽는다. `.bak`과 `.journal.jsonl`도 있으므로 제외한다.

## 변경 범위
- docs/02-specs.md 갱신, todo 항목 삭제

## 리스크
- 세션 JSON이 수 MB까지 커져서, 목록을 만들 때 전체를 읽으면 느릴 수 있다.

## 다음 작업
- 1단계 worker 이식
