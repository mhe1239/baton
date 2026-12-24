import json
import re

import pytest

import worker
from test_jobs import SID, TOK, _wait_done

NEW_SID = "87654321-1234-1234-1234-123456789abc"
JSID = "session_fox_1798106577892_0123456789abcdef"


def _usage(total):
    return {"input_tokens": 1, "cache_read_input_tokens": total - 3, "cache_creation_input_tokens": 2, "output_tokens": 999}


def _claude(tmp_path, monkeypatch, rows, sid=SID):
    monkeypatch.setattr(worker, "PROJECTS_DIR", tmp_path / "claude-projects")
    folder = worker.PROJECTS_DIR / re.sub(r"[^A-Za-z0-9]", "-", str(tmp_path))
    folder.mkdir(parents=True, exist_ok=True)
    (folder / f"{sid}.jsonl").write_text("\n".join(json.dumps(r) for r in rows), encoding="utf-8")


def _assistant(total, **extra):
    return {"type": "assistant", "message": {"content": [{"type": "text", "text": "a"}], "usage": _usage(total)}, **extra}


def _jcode(messages, **extra):
    worker.JCODE_DIR.mkdir(parents=True, exist_ok=True)
    (worker.JCODE_DIR / f"{JSID}.json").write_text(json.dumps({"id": JSID, "messages": messages, **extra}), encoding="utf-8")


def _fake_run(monkeypatch, summary=None):
    calls = []

    def run(task, agent, work_dir):
        calls.append((task.session_id, task.prompt))
        if task.prompt == worker.HANDOFF_REQUEST:
            return summary or {"ok": True, "output": "요약", "session_id": task.session_id}
        return {"ok": True, "output": "out", "session_id": NEW_SID if task.session_id == "new" else task.session_id}

    monkeypatch.setattr(worker, "_run", run)
    return calls


def _job(tmp_path, prompt="p", sid=SID, agent="claude"):
    d = worker.create_job(worker.Task(prompt=prompt, cwd=str(tmp_path), session_id=sid, agent=agent), x_token=TOK)
    return _wait_done(d["job_id"])["result"]


def _free(key):
    lock = worker.try_lock(key)
    if lock:
        lock.release()
    return lock is not None


def test_claude_context_tokens(tmp_path, monkeypatch):
    _claude(tmp_path, monkeypatch, [_assistant(50), _assistant(120), _assistant(900, isSidechain=True), {
        "type": "assistant", "message": {"model": "<synthetic>", "usage": {"input_tokens": 0}}}])
    assert worker.context_tokens("claude", str(tmp_path), SID) == 120


def test_context_tokens_with_unicode_line_separator(tmp_path, monkeypatch):
    _claude(tmp_path, monkeypatch, [])
    row = _assistant(120)
    row["message"]["content"][0]["text"] = "a\u2028b"
    next(worker.PROJECTS_DIR.glob("*/*.jsonl")).write_text(json.dumps(row, ensure_ascii=False), encoding="utf-8")
    assert worker.context_tokens("claude", str(tmp_path), SID) == 120


def test_compacted_session_counts_only_later_usage(tmp_path, monkeypatch):
    boundary = {"type": "system", "subtype": "compact_boundary"}
    _claude(tmp_path, monkeypatch, [_assistant(120), boundary])
    assert worker.context_tokens("claude", str(tmp_path), SID) == 0
    _claude(tmp_path, monkeypatch, [_assistant(120), boundary, _assistant(30)])
    assert worker.context_tokens("claude", str(tmp_path), SID) == 30


def test_jcode_context_tokens(tmp_path):
    _jcode([{"role": "assistant", "token_usage": _usage(70)}, {"role": "user"}, {"role": "assistant", "token_usage": _usage(80)}])
    assert worker.context_tokens("jcode", str(tmp_path), JSID) == 80


@pytest.mark.parametrize("agent,sid", [("claude", SID), ("jcode", JSID), ("claude", "new"), ("jcode", "../x"), ("claude", None)])
def test_unknown_context_is_zero(tmp_path, monkeypatch, agent, sid):
    monkeypatch.setattr(worker, "PROJECTS_DIR", tmp_path / "none")
    assert worker.context_tokens(agent, str(tmp_path), sid) == 0


def test_threshold_is_30_percent_of_window(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "CONTEXT_WINDOW", 400)
    calls = _fake_run(monkeypatch)
    _claude(tmp_path, monkeypatch, [_assistant(119)])
    assert _job(tmp_path)["session_id"] == SID
    assert calls == [(SID, "p")]
    calls.clear()
    _claude(tmp_path, monkeypatch, [_assistant(120)])
    assert _job(tmp_path)["session_id"] == NEW_SID
    assert calls == [(SID, worker.HANDOFF_REQUEST), ("new", f"p\n\n{worker.HANDOFF_MARK}\n요약")]


def test_latest_session_request_also_moves(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "CONTEXT_WINDOW", 4)
    _claude(tmp_path, monkeypatch, [_assistant(100)])
    _fake_run(monkeypatch)
    assert _job(tmp_path, sid=None)["session_id"] == NEW_SID


@pytest.mark.parametrize("summary", [{"ok": False, "output": "오류"}, {"ok": True, "output": "(출력 없음)"}])
def test_failed_summary_runs_in_old_session(tmp_path, monkeypatch, summary):
    monkeypatch.setattr(worker, "CONTEXT_WINDOW", 4)
    _claude(tmp_path, monkeypatch, [_assistant(100)])
    calls = _fake_run(monkeypatch, summary)
    assert _job(tmp_path)["session_id"] == SID
    assert calls[-1] == (SID, "p")


def test_slash_prompt_stays(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "CONTEXT_WINDOW", 4)
    _claude(tmp_path, monkeypatch, [_assistant(100)])
    calls = _fake_run(monkeypatch)
    _job(tmp_path, prompt="/compact")
    assert calls == [(SID, "/compact")]


def test_jcode_too_long_runs_in_old_session(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "CONTEXT_WINDOW", 4)
    _jcode([{"role": "assistant", "token_usage": _usage(100)}])
    calls = _fake_run(monkeypatch)
    prompt = "x" * 29990
    assert _job(tmp_path, prompt=prompt, sid=JSID, agent="jcode")["session_id"] == JSID
    assert calls[-1] == (JSID, prompt)


def test_busy_folder_runs_in_old_session(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "CONTEXT_WINDOW", 4)
    _claude(tmp_path, monkeypatch, [_assistant(100)])
    calls = _fake_run(monkeypatch)
    lock = worker.try_lock(worker._dir_key("claude", str(tmp_path)))
    try:
        _job(tmp_path)
        assert calls == [(SID, "p")]
        assert not _free(worker._dir_key("claude", str(tmp_path)))  # 남의 잠금은 풀지 않는다
    finally:
        lock.release()


@pytest.mark.parametrize("fail", [False, True])
def test_both_locks_held_then_released(tmp_path, monkeypatch, fail):
    monkeypatch.setattr(worker, "CONTEXT_WINDOW", 4)
    _claude(tmp_path, monkeypatch, [_assistant(100)])
    keys = [f"claude:{SID}", worker._dir_key("claude", str(tmp_path))]
    seen = []

    def run(task, agent, work_dir):
        seen.append([_free(k) for k in keys])
        if fail and task.session_id == "new":
            raise RuntimeError("boom")
        return {"ok": True, "output": "요약", "session_id": NEW_SID}

    monkeypatch.setattr(worker, "_run", run)
    result = _job(tmp_path)
    assert result["ok"] is not fail
    assert seen == [[False, False], [False, False]]
    for k in keys:  # 결과를 알린 직후에 푼다
        with worker._locks_guard:
            lock = worker._locks[k]
        assert lock.acquire(timeout=5)
        lock.release()


def test_run_endpoint_never_moves(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "CONTEXT_WINDOW", 4)
    _claude(tmp_path, monkeypatch, [_assistant(100)])
    calls = _fake_run(monkeypatch)
    worker.run_claude(worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID, agent="claude"), x_token=TOK)
    assert calls == [(SID, "p")]


@pytest.mark.parametrize("nl", ["\n", "\r\n"])
@pytest.mark.parametrize("prompt", ["줄 하나\n둘\n", "x" * 3990])
def test_claude_shows_only_the_prompt(tmp_path, monkeypatch, nl, prompt):
    text = f"{prompt}\n\n{worker.HANDOFF_MARK}\n요약".replace("\n", nl)
    _claude(tmp_path, monkeypatch, [{"type": "user", "uuid": "u", "message": {"content": text}}])
    assert worker.claude_history(str(tmp_path), SID)[0]["user"] == prompt.replace("\n", nl)
    s = worker.list_sessions(str(tmp_path))[0]
    assert "baton" not in s["title"] + s["preview"]


def test_jcode_shows_only_the_prompt(tmp_path):
    text = f"고쳐 줘\n\n{worker.HANDOFF_MARK}\n요약"
    _jcode([{"id": "m", "role": "user", "content": [{"type": "text", "text": text}]}],
           title=text.replace("\n", " ")[:20], working_dir=str(tmp_path))
    assert worker.jcode_history(JSID)[0]["user"] == "고쳐 줘"
    s = worker.list_jcode_sessions(str(tmp_path))[0]
    assert (s["title"], s["preview"]) == ("고쳐 줘", "고쳐 줘")


def _journal(*lines):
    (worker.JCODE_DIR / f"{JSID}.journal.jsonl").write_text("\n".join(lines), encoding="utf-8")


def _entry(*messages):
    return json.dumps({"meta": {}, "append_messages": list(messages)})


def test_jcode_journal_counts_toward_context(tmp_path):
    _jcode([{"id": "a", "role": "assistant", "token_usage": _usage(70)}])
    _journal(json.dumps({"meta": {}}), _entry({"id": "b", "role": "assistant", "token_usage": _usage(90)}, {"id": "c", "role": "user"}))
    assert worker.context_tokens("jcode", str(tmp_path), JSID) == 90


def test_jcode_journal_already_in_session_is_ignored(tmp_path):
    _jcode([{"id": "a", "role": "assistant", "token_usage": _usage(70)}, {"id": "b", "role": "assistant", "token_usage": _usage(80)}])
    _journal(_entry({"id": "a", "role": "assistant", "token_usage": _usage(70)}))
    assert worker.context_tokens("jcode", str(tmp_path), JSID) == 80


@pytest.mark.parametrize("bad", ["", "{broken", "[]", '{"append_messages": 3}', '{"append_messages": [3, {"id": [], "role": "assistant"}]}'])
def test_broken_jcode_journal_keeps_session_tokens(tmp_path, bad):
    _jcode([{"id": "a", "role": "assistant", "token_usage": _usage(70)}])
    _journal(bad)
    assert worker.context_tokens("jcode", str(tmp_path), JSID) == 70
