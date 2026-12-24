import json
import os
import re
from types import SimpleNamespace

os.environ.setdefault("SECRET_TOKEN", "test")  # worker import 전에 필요

import worker

SID = "12345678-1234-1234-1234-123456789abc"


def _use_fake_claude(monkeypatch, stdout="", stderr="", returncode=0):
    calls = []

    def fake_run(argv, **kwargs):
        calls.append((argv, kwargs))
        return SimpleNamespace(stdout=stdout, stderr=stderr, returncode=returncode)

    monkeypatch.setattr(worker.shutil, "which", lambda _: "claude")
    monkeypatch.setattr(worker.subprocess, "run", fake_run)
    return calls


def test_list_sessions_order_and_title(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "PROJECTS_DIR", tmp_path)
    folder = tmp_path / "C--a-b-c"
    folder.mkdir()

    f1 = folder / "aaaaaaaa-0000-0000-0000-000000000001.jsonl"
    f1.write_text(
        "\n".join([
            json.dumps({"type": "session-owner"}),
            "not json",
            json.dumps({"type": "user", "message": {"content": "<local-command-caveat>x"}}),
            json.dumps({"type": "user", "message": {"content": "first prompt\nline2"}}),
            json.dumps({"type": "user", "message": {"content": "second"}}),
        ]) + "\n",
        encoding="utf-8",
    )
    f2 = folder / "aaaaaaaa-0000-0000-0000-000000000002.jsonl"
    f2.write_text(
        "\n".join([
            json.dumps({"type": "user", "message": {"content": [{"type": "tool_result", "content": "x"}]}}),
            json.dumps({"type": "user", "message": {"content": [{"type": "text", "text": "hello there"}]}}),
        ]) + "\n",
        encoding="utf-8",
    )
    os.utime(f1, (1000, 1000))
    os.utime(f2, (2000, 2000))

    sessions = worker.list_sessions("C:\\a\\b-c")
    assert [s["id"] for s in sessions] == [f2.stem, f1.stem]
    assert [s["title"] for s in sessions] == ["hello there", "first prompt line2"]


def test_list_sessions_missing_and_title_limits(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "PROJECTS_DIR", tmp_path)
    assert worker.list_sessions(str(tmp_path / "no-such-folder")) == []

    folder = tmp_path / "C--x"
    folder.mkdir()
    long_file = folder / "bbbbbbbb-0000-0000-0000-000000000001.jsonl"
    long_file.write_text(
        json.dumps({"type": "user", "message": {"content": "x" * 100}}) + "\n",
        encoding="utf-8",
    )
    none_file = folder / "bbbbbbbb-0000-0000-0000-000000000002.jsonl"
    none_file.write_text(
        json.dumps({"type": "session-owner"}) + "\n",
        encoding="utf-8",
    )

    sessions = {s["id"]: s for s in worker.list_sessions("C:\\x")}
    assert len(sessions[long_file.stem]["title"]) == 60
    assert sessions[none_file.stem]["title"] == "(제목 없음)"


def test_run_resume_args(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "PROJECTS_DIR", tmp_path / "proj")  # 세션 폴더 없음
    stdout = json.dumps({"result": "hi", "session_id": SID, "is_error": False})
    calls = _use_fake_claude(monkeypatch, stdout=stdout)

    data = worker.run_claude(
        worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID),
        x_token=worker.SECRET_TOKEN,
    )
    assert calls[0][0] == ["claude", "-p", "--output-format", "json", "--resume", SID]
    assert calls[0][1]["cwd"] == str(tmp_path)
    assert data["ok"] is True
    assert data["output"] == "hi"
    assert data["session_id"] == SID
    assert data["cwd"] == str(tmp_path)
    assert data["agent"] == "claude"

    data = worker.run_claude(
        worker.Task(prompt="p", cwd=str(tmp_path)),
        x_token=worker.SECRET_TOKEN,
    )
    assert "--resume" not in calls[1][0]
    assert calls[1][0] == ["claude", "-p", "--output-format", "json"]
    assert data["ok"] is True


def test_run_bad_session_id(tmp_path, monkeypatch):
    calls = _use_fake_claude(monkeypatch)

    data = worker.run_claude(
        worker.Task(prompt="p", cwd=str(tmp_path), session_id="x; rm -rf"),
        x_token=worker.SECRET_TOKEN,
    )
    assert data["ok"] is False
    assert data["output"] == "잘못된 세션 ID"
    assert data["session_id"] is None
    assert calls == []


def test_run_missing_session(tmp_path, monkeypatch):
    _use_fake_claude(
        monkeypatch,
        stdout="",
        stderr="No conversation found with session ID: " + SID,
        returncode=1,
    )

    data = worker.run_claude(
        worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID),
        x_token=worker.SECRET_TOKEN,
    )
    assert data["ok"] is False
    assert data["output"] == "세션을 찾을 수 없음. 새 대화로 다시 보내세요"
    assert data["session_id"] is None
    assert data["cwd"] == str(tmp_path)


def test_run_non_json_keeps_session(tmp_path, monkeypatch):
    _use_fake_claude(monkeypatch, stdout="plain", stderr="", returncode=0)

    data = worker.run_claude(
        worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID),
        x_token=worker.SECRET_TOKEN,
    )
    assert data["ok"] is True
    assert data["output"] == "plain"
    assert data["session_id"] == SID
    assert data["cwd"] == str(tmp_path)


def test_run_latest_session(tmp_path, monkeypatch):
    proj = tmp_path / "proj"
    monkeypatch.setattr(worker, "PROJECTS_DIR", proj)
    w = tmp_path / "w"
    w.mkdir()
    folder = proj / re.sub(r"[^A-Za-z0-9]", "-", str(w))
    folder.mkdir(parents=True)
    sid1 = "11111111-1111-1111-1111-111111111111"
    sid2 = "22222222-2222-2222-2222-222222222222"
    f1 = folder / f"{sid1}.jsonl"
    f2 = folder / f"{sid2}.jsonl"
    f1.write_text("", encoding="utf-8")
    f2.write_text("", encoding="utf-8")
    os.utime(f1, (1000, 1000))
    os.utime(f2, (2000, 2000))
    calls = _use_fake_claude(
        monkeypatch,
        stdout=json.dumps({"result": "hi", "session_id": sid2, "is_error": False}),
    )

    data = worker.run_claude(
        worker.Task(prompt="p", cwd=str(w)),
        x_token=worker.SECRET_TOKEN,
    )
    assert calls[0][0][-2:] == ["--resume", sid2]
    assert data["ok"] is True
    assert data["session_id"] == sid2


def test_run_new_session(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "PROJECTS_DIR", tmp_path / "proj")
    w = tmp_path / "w"
    w.mkdir()
    calls = _use_fake_claude(monkeypatch, stdout=json.dumps({"result": "hi"}))
    data = worker.run_claude(
        worker.Task(prompt="p", cwd=str(w), session_id="new"),
        x_token=worker.SECRET_TOKEN,
    )
    assert "--resume" not in calls[0][0]
    assert data["ok"] is True
    assert data["session_id"] is None

    calls = _use_fake_claude(monkeypatch, stdout="plain")
    data = worker.run_claude(
        worker.Task(prompt="p", cwd=str(w), session_id="new"),
        x_token=worker.SECRET_TOKEN,
    )
    assert "--resume" not in calls[0][0]
    assert data["output"] == "plain"
    assert data["session_id"] is None


def test_run_none_without_sessions(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "PROJECTS_DIR", tmp_path / "proj")
    w = tmp_path / "w"
    w.mkdir()
    calls = _use_fake_claude(monkeypatch, stdout=json.dumps({"result": "hi"}))

    data = worker.run_claude(
        worker.Task(prompt="p", cwd=str(w)),
        x_token=worker.SECRET_TOKEN,
    )
    assert calls[0][0] == ["claude", "-p", "--output-format", "json"]
    assert data["session_id"] is None


def test_run_jcode(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "AGENT", "jcode")
    calls = []

    def fake_run(argv, **kwargs):
        calls.append((argv, kwargs))
        return SimpleNamespace(stdout="out", stderr="", returncode=0)

    monkeypatch.setattr(worker.shutil, "which", lambda _: "jcode")
    monkeypatch.setattr(worker.subprocess, "run", fake_run)

    data = worker.run_claude(
        worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID),
        x_token=worker.SECRET_TOKEN,
    )
    assert calls[0][0] == ["jcode", "run", "--", "p"]
    assert data["ok"] is True
    assert data["output"] == "out"
    assert data["session_id"] is None
    assert data["agent"] == "jcode"


def test_sessions_jcode(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "AGENT", "jcode")
    data = worker.sessions(
        worker.SessionsReq(cwd=str(tmp_path)),
        x_token=worker.SECRET_TOKEN,
    )
    assert data["sessions"] == []
    assert data["agent"] == "jcode"


def test_list_projects(tmp_path, monkeypatch):
    proj = tmp_path / "proj"
    proj.mkdir()
    monkeypatch.setattr(worker, "PROJECTS_DIR", proj)
    r1 = tmp_path / "r1"
    (r1 / ".git").mkdir(parents=True)
    r2 = tmp_path / "r2"
    r2.mkdir()
    (r2 / ".git").write_text("gitdir: x", encoding="utf-8")
    plain = tmp_path / "plain"
    plain.mkdir()
    gone = tmp_path / "gone"

    def add_folder(name, cwd, mtime, filename="session.jsonl"):
        folder = proj / name
        folder.mkdir(parents=True, exist_ok=True)
        f = folder / filename
        f.write_text(
            "\n".join([
                json.dumps({"type": "session-owner"}),
                "not json",
                json.dumps({"type": "user", "cwd": cwd}),
            ]) + "\n",
            encoding="utf-8",
        )
        os.utime(f, (mtime, mtime))

    add_folder("a", str(r1), 1000)
    add_folder("b", str(r2), 2000)
    add_folder("c", str(plain), 3000)
    add_folder("d", str(gone), 4000)
    add_folder("e", str(r1), 500)  # 오래된 중복

    assert worker.list_projects() == [str(r2), str(r1)]


def _app_record(base, name, data):
    d = base / "claude_x" / "claude-code-sessions" / "acct" / "org"
    d.mkdir(parents=True, exist_ok=True)
    (d / name).write_text(data if isinstance(data, str) else json.dumps(data), encoding="utf-8")


def test_app_titles(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "APP_DATA_DIR", tmp_path)
    _app_record(tmp_path, "local_1.json", {
        "cliSessionId": "s1", "title": "Prompt audit",
        "lastAssistantCliSessionId": "s2", "priorCliSessionIds": ["s0"],
    })
    _app_record(tmp_path, "local_2.json", "{broken")
    _app_record(tmp_path, "local_3.json", {"cliSessionId": "s3"})  # 제목 없음 → 제외
    _app_record(tmp_path, "scheduled-tasks.json", {"cliSessionId": "s9", "title": "x"})  # local_ 아님
    assert worker.app_titles() == {"s0": "Prompt audit", "s1": "Prompt audit", "s2": "Prompt audit"}

    monkeypatch.setattr(worker, "APP_DATA_DIR", None)  # LOCALAPPDATA 없는 PC(WSL·Linux)
    assert worker.app_titles() == {}


def test_list_sessions_app_title(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "PROJECTS_DIR", tmp_path / "proj")
    monkeypatch.setattr(worker, "APP_DATA_DIR", tmp_path / "app")
    folder = tmp_path / "proj" / "C--x"
    folder.mkdir(parents=True)
    a = "aaaaaaaa-0000-0000-0000-00000000000a"
    b = "aaaaaaaa-0000-0000-0000-00000000000b"
    for sid in (a, b):
        (folder / f"{sid}.jsonl").write_text(
            json.dumps({"type": "user", "message": {"content": "first prompt"}}) + "\n", encoding="utf-8")
    _app_record(tmp_path / "app", "local_1.json", {"cliSessionId": a, "title": "Prompt audit"})

    sessions = {s["id"]: s for s in worker.list_sessions("C:\\x")}
    assert sessions[a]["title"] == "Prompt audit" and sessions[a]["app"] is True
    assert sessions[b]["title"] == "first prompt" and sessions[b]["app"] is False


def test_list_all_sessions(tmp_path, monkeypatch):
    proj = tmp_path / "proj"
    monkeypatch.setattr(worker, "PROJECTS_DIR", proj)
    monkeypatch.setattr(worker, "APP_DATA_DIR", tmp_path / "app")

    def add(folder, sid, cwd, mtime, prompt="hi"):
        d = proj / folder
        d.mkdir(parents=True, exist_ok=True)
        f = d / f"{sid}.jsonl"
        lines = [json.dumps({"type": "session-owner"})]
        if cwd:
            lines.append(json.dumps({"type": "user", "cwd": cwd, "message": {"content": prompt}}))
        f.write_text("\n".join(lines) + "\n", encoding="utf-8")
        os.utime(f, (mtime, mtime))

    s = [f"cccccccc-0000-0000-0000-00000000000{i}" for i in range(5)]
    add("A", s[0], "C:\\a", 1000, "old a")
    add("A", s[1], "C:\\a", 3000, "new a")
    add("B", s[2], "C:\\scratch-1", 2000, "app chat")
    add("B", s[3], None, 4000)  # cwd 없음 → 이어갈 수 없어 제외
    (proj / "A" / s[4]).mkdir()  # 서브에이전트 폴더(.jsonl 아님) 무시
    _app_record(tmp_path / "app", "local_1.json", {"cliSessionId": s[2], "title": "도구 설치"})

    out = worker.list_all_sessions()
    assert [x["id"] for x in out] == [s[1], s[2], s[0]]
    assert [x["cwd"] for x in out] == ["C:\\a", "C:\\scratch-1", "C:\\a"]
    assert [x["title"] for x in out] == ["new a", "도구 설치", "old a"]
    assert [x["app"] for x in out] == [False, True, False]
    assert [x["id"] for x in worker.list_all_sessions(limit=1)] == [s[1]]

    r = worker.sessions(worker.SessionsReq(all=True), x_token=worker.SECRET_TOKEN)
    assert [x["id"] for x in r["sessions"]] == [s[1], s[2], s[0]]
    assert r["agent"] == worker.AGENT
