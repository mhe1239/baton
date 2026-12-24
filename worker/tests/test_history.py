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
        {"user": "q3", "assistant": "a3", "id": ""},
        {"user": "q4", "assistant": "a4", "id": ""},
        {"user": "q5", "assistant": "a5", "id": ""},
    ]


def test_history_takes_last_assistant_text(session):
    cwd, write = session
    write([UB("q1"), A("thinking aloud"), TOOL_USE, TOOL_RESULT, A("final answer")])
    assert worker.claude_history(cwd, SID) == [{"user": "q1", "assistant": "final answer", "id": ""}]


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
        {"user": "q1", "assistant": "a1", "id": ""},
        {"user": "q2", "assistant": "", "id": ""},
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
    assert worker.history(worker.HistoryReq(cwd=cwd, session_id=SID), x_token=TOK) == {"turns": [{"user": "q1", "assistant": "a1", "id": ""}]}


def test_history_missing_file_empty(session):
    cwd, _ = session
    assert worker.history(worker.HistoryReq(cwd=cwd, session_id=SID), x_token=TOK) == {"turns": []}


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


# Task 5: jcode (~/.jcode/sessions/<id>.json, messages[] with role/content blocks)

JSID = "session_fox_1798106577892_0123456789abcdef"


def jm(role, *blocks, system=False):
    m = {"id": "message_1", "role": role, "content": list(blocks), "timestamp": "2026-12-24T10:02:57Z"}
    if system:
        m["display_role"] = "system"
    return m


def T(text):
    return {"type": "text", "text": text}


J_TOOL_USE = {"type": "tool_use", "id": "toolu_1", "name": "bash", "input": {}}
J_THINK = {"type": "anthropic_thinking", "thinking": "hmm"}
J_RESULT = {"type": "tool_result", "tool_use_id": "toolu_1", "content": "out"}


@pytest.fixture
def jsession(tmp_path):
    cwd = tmp_path / "proj"
    cwd.mkdir(exist_ok=True)
    worker.JCODE_DIR.mkdir(parents=True, exist_ok=True)

    def write(messages, sid=JSID, updated="2026-12-24T10:00:00Z"):
        data = {"id": sid, "title": "t", "updated_at": updated, "working_dir": str(cwd), "messages": messages}
        (worker.JCODE_DIR / f"{sid}.json").write_text(json.dumps(data), encoding="utf-8")

    return str(cwd), write


def test_jcode_history_pairs_and_filters(jsession):
    cwd, write = jsession
    write([
        jm("user", T("<system-reminder>ctx</system-reminder>"), system=True),
        jm("user", T("q1")),
        jm("assistant", J_THINK, T("let me look"), J_TOOL_USE),
        jm("user", J_RESULT, T("[Attached image associated with the preceding tool result: x.png]")),
        jm("assistant", T("a1")),
        jm("user", T("q2")),
        jm("assistant", T("a2"), T("a2 final")),
        jm("user", T("q3")),
        jm("assistant", T("a3")),
        jm("user", T("q4")),
    ])
    req = worker.HistoryReq(cwd=cwd, session_id=JSID, agent="jcode")
    assert worker.history(req, x_token=TOK) == {"turns": [
        {"user": "q2", "assistant": "a2 final", "id": "message_1"},
        {"user": "q3", "assistant": "a3", "id": "message_1"},
        {"user": "q4", "assistant": "", "id": "message_1"},
    ]}


def test_jcode_history_bad_id_or_missing(jsession):
    cwd, write = jsession
    write([jm("user", T("q1"))])
    for sid in (JSID + "\n", "../x", "session_fox_1_00"):
        assert worker.history(worker.HistoryReq(cwd=cwd, session_id=sid, agent="jcode"), x_token=TOK) == {"turns": []}
    other = "session_cat_1_0123456789abcdef"
    assert worker.history(worker.HistoryReq(cwd=cwd, session_id=other, agent="jcode"), x_token=TOK) == {"turns": []}


def test_jcode_history_truncates_4000(jsession):
    cwd, write = jsession
    write([jm("user", T("q" * 5000)), jm("assistant", T("a" * 5000))])
    turn = worker.jcode_history(JSID)[0]
    assert len(turn["user"]) == 4000 and len(turn["assistant"]) == 4000


def test_jcode_session_preview(jsession):
    cwd, write = jsession
    write([jm("user", T("question\none")), jm("assistant", T("x" * 200), J_TOOL_USE), jm("user", J_RESULT)])
    s = worker.sessions(worker.SessionsReq(cwd=cwd, agent="jcode"), x_token=TOK)["sessions"][0]
    assert s["preview"] == "x" * 80
    write([jm("user", T("only\nquestion"))])
    s = worker.sessions(worker.SessionsReq(cwd=cwd, agent="jcode"), x_token=TOK)["sessions"][0]
    assert s["preview"] == "only question"


# 같은 문장 구분: 질문마다 기록의 ID를 준다

def test_history_question_ids(session):
    cwd, write = session
    write([{**U("go on"), "uuid": "u1"}, {**A("a1"), "uuid": "a1"}, {**TOOL_RESULT, "uuid": "t1"}, {**U("go on"), "uuid": "u2"}])
    assert [t["id"] for t in worker.claude_history(cwd, SID)] == ["u1", "u2"]


def test_history_id_not_a_string_is_blank(session):
    cwd, write = session
    write([{**U("q1"), "uuid": 3}])
    assert worker.claude_history(cwd, SID)[0]["id"] == ""


def test_inserted_user_lines_are_not_questions(session):
    cwd, write = session
    write([
        {**U("This session is being continued"), "isCompactSummary": True, "uuid": "c1"},
        {**U("real question"), "uuid": "u1"},
        {**UB("Base directory for this skill: x"), "isMeta": True, "uuid": "m1"},
    ])
    assert worker.claude_history(cwd, SID) == [{"user": "real question", "assistant": "", "id": "u1"}]
    s = worker.list_sessions(cwd)[0]
    assert (s["title"], s["preview"]) == ("real question", "real question")


def test_unicode_line_separators_do_not_split_records(session):
    cwd, write = session
    text = "a\u2028b\u2029c\u0085d"
    write([json.dumps(o, ensure_ascii=False) for o in (U(text), A(text))])
    assert worker.claude_history(cwd, SID) == [{"user": text, "assistant": text, "id": ""}]
    assert worker.list_sessions(cwd)[0]["preview"] == text


def test_skill_command_is_its_own_question(session):
    cwd, write = session
    command = "<command-message>myskill</command-message>\n<command-name>/myskill</command-name>\n<command-args>foo\nbar</command-args>"
    write([
        U("q1"), A("a1"),
        {**U(command), "uuid": "u2"},
        {**UB("Base directory for this skill: x"), "isMeta": True},
        A("a2"),
        U("<command-message>other</command-message>\n<command-name>/other</command-name>"),
        A("a3"),
    ])
    assert worker.claude_history(cwd, SID) == [
        {"user": "q1", "assistant": "a1", "id": ""},
        {"user": "/myskill foo\nbar", "assistant": "a2", "id": "u2"},
        {"user": "/other", "assistant": "a3", "id": ""},
    ]


def test_question_after_inserted_block(session):
    cwd, write = session
    blocks = [{"type": "text", "text": t} for t in ("<ide_opened_file>The user opened x</ide_opened_file>", "q2")]
    write([U("q1"), A("a1"), {"type": "user", "message": {"content": blocks}}, A("a2")])
    assert worker.claude_history(cwd, SID) == [
        {"user": "q1", "assistant": "a1", "id": ""},
        {"user": "q2", "assistant": "a2", "id": ""},
    ]


def test_question_starting_with_a_paste(session):
    cwd, write = session
    write([U('<pasted_content id="ab12">\npasted\n</pasted_content id="ab12">\nfix this'), A("a1")])
    assert worker.claude_history(cwd, SID) == [{"user": "pasted\nfix this", "assistant": "a1", "id": ""}]
    assert worker.list_sessions(cwd)[0]["title"] == "pasted fix this"
