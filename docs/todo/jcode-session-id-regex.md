# jcode 세션 ID 정규식 확정

- 조사로 확인한 형식: `session_<동물>_<밀리초>_<16자리 hex>`
- 후보: `^session_[a-z]+_\d+_[0-9a-f]{16}$`
- note PC의 `~/.jcode/sessions/` 파일명 몇 개로 확인한 뒤 worker 검증에 넣는다
- 동물 이름에 대문자, 숫자, `-`가 들어가는지 확인한다
