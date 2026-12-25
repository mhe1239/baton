"""PostToolUse hook for loop runs: at 30% of a 400k window, tell the run to write its handoff and stop."""
import json, sys

LIMIT = 400_000 * 30 // 100


def used(path):
    n = 0
    with open(path, encoding="utf-8", errors="replace") as fh:
        for line in fh:
            try:
                d = json.loads(line)
            except ValueError:
                continue
            if isinstance(d, dict) and d.get("type") == "assistant" and not d.get("isSidechain"):
                u = (d.get("message") or {}).get("usage") or {}
                n = sum(u.get(k) or 0 for k in ("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")) or n
    return n


if __name__ == "__main__":
    n = used(json.load(sys.stdin)["transcript_path"])
    if n >= LIMIT:
        print(json.dumps({"hookSpecificOutput": {"hookEventName": "PostToolUse", "additionalContext":
            f"컨텍스트 한도: {n} 토큰 (400k의 {n / 4000:.0f}%). 새 작업을 시작하지 말고 핸드오프 파일을 쓴 뒤 끝낸다."}}))
