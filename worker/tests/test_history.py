import json
import os
import re
from pathlib import Path

import pytest
from fastapi import HTTPException

import worker

TOK = worker.SECRET_TOKEN
SID = "12345678-1234-1234-1234-123456789abc"


def U(text):
    return {"type": "user", "message": {"content": text}}


def UB(text):
    return {"type": "user", "message": {"content": [{"type": "text", "text": text}]}}


def A(*texts):
    return {"type": "assistant", "message": {"content": [{"type": "text", "text": t} for t in texts]}}


TOOL_USE = {"type": "assistant", "message": {"content": [{"type": "tool_use", "name": "Bash", "input": {}}]}}
TOOL_RESULT = {"type": "user", "message": {"content": [{"type": "tool_result", "content": "x"}]}}


@pytest.fixture
def session(tmp_path, monkeypatch):
    projects_dir = tmp_path / "claude-projects"
    monkeypatch.setattr(worker, "PROJECTS_DIR", projects_dir)
    monkeypatch.setattr(worker, "APP_DATA_DIR", None)
    cwd = tmp_path / "proj"
    cwd.mkdir()
    folder = projects_dir / re.sub(r"[^A-Za-z0-9]", "-", str(cwd))
    folder.mkdir(parents=True)

    def write(lines, sid=SID, mtime=None):
        f = folder / f"{sid}.jsonl"
        f.write_text("\n".join(l if isinstance(l, str) else json.dumps(l) for l in lines) + "\n", encoding="utf-8")
        if mtime:
            os.utime(f, (mtime, mtime))
        return f

    return str(cwd), write


def test_history_last_three_pairs(session):
    cwd, write = session
    lines = []
    for i in range(1, 6):
        lines += [U(f"q{i}"), A(f"a{i}")]
    write(lines)
    assert worker.claude_history(cwd, SID) == [
        {"user": "q3", "assistant": "a3"},
        {"user": "q4", "assistant": "a4"},
        {"user": "q5", "assistant": "a5"},
    ]


def test_history_takes_last_assistant_text(session):
    cwd, write = session
    write([UB("q1"), A("thinking aloud"), TOOL_USE, TOOL_RESULT, A("final answer")])
    assert worker.claude_history(cwd, SID) == [{"user": "q1", "assistant": "final answer"}]


def test_history_skips_system_and_tool_result(session):
    cwd, write = session
    write([
        {"type": "summary"},
        "not json",
        U("<local-command-caveat>x"),
        U("q1"),
        TOOL_USE,
        TOOL_RESULT,
        A("a1"),
        U("q2"),
    ])
    assert worker.claude_history(cwd, SID) == [
        {"user": "q1", "assistant": "a1"},
        {"user": "q2", "assistant": ""},
    ]


def test_history_truncates_4000(session):
    cwd, write = session
    write([U("q" * 5000), A("a" * 5000)])
    turn = worker.claude_history(cwd, SID)[0]
    assert len(turn["user"]) == 4000 and len(turn["assistant"]) == 4000


def test_history_rejects_bad_id_and_outside_root(session, tmp_path):
    cwd, write = session
    write([U("q1"), A("a1")])
    for sid in (SID + "\n", "../x", "new"):
        assert worker.history(worker.HistoryReq(cwd=cwd, session_id=sid), x_token=TOK) == {"turns": []}
    assert worker.history(worker.HistoryReq(cwd=str(tmp_path.parent), session_id=SID), x_token=TOK) == {"turns": []}
    assert worker.history(worker.HistoryReq(cwd=cwd, session_id=SID), x_token=TOK) == {"turns": [{"user": "q1", "assistant": "a1"}]}


def test_history_missing_file_empty(session):
    cwd, _ = session
    assert worker.history(worker.HistoryReq(cwd=cwd, session_id=SID), x_token=TOK) == {"turns": []}


def test_history_jcode_empty_for_now(session):
    cwd, _ = session
    req = worker.HistoryReq(cwd=cwd, session_id="session_fox_1_0123456789abcdef", agent="jcode")
    assert worker.history(req, x_token=TOK) == {"turns": []}


def test_history_bad_token_403(session):
    cwd, _ = session
    with pytest.raises(HTTPException) as e:
        worker.history(worker.HistoryReq(cwd=cwd, session_id=SID), x_token="bad")
    assert e.value.status_code == 403


# Task 4: /sessions limit + preview

def test_sessions_limit(session):
    cwd, write = session
    for i in range(5):
        write([U(f"q{i}")], sid=f"aaaaaaaa-0000-0000-0000-00000000000{i}", mtime=1000 + i)
    data = worker.sessions(worker.SessionsReq(cwd=cwd, limit=3), x_token=TOK)
    assert [s["id"][-1] for s in data["sessions"]] == ["4", "3", "2"]


def test_session_preview_last_text(session):
    cwd, write = session
    write([U("first question"), A("answer one"), U("second\nquestion"), TOOL_USE, TOOL_RESULT, A("final " + "x" * 200)])
    s = worker.sessions(worker.SessionsReq(cwd=cwd), x_token=TOK)["sessions"][0]
    assert s["title"] == "first question"
    assert s["preview"] == ("final " + "x" * 200)[:80]


def test_session_preview_user_when_no_answer(session):
    cwd, write = session
    write([U("only\nquestion")])
    s = worker.sessions(worker.SessionsReq(cwd=cwd), x_token=TOK)["sessions"][0]
    assert s["preview"] == "only question"
