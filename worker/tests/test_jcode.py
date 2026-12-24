import json
import os
import re
from types import SimpleNamespace

import worker

J1 = "session_buffalo_1798077750649_2ff663d6ff2618f7"
J2 = "session_crab_1798106641915_66c8ae12f20244be"
J3 = "session_horse_1798077727931_2e514785afa2827c"
UUID = "12345678-1234-1234-1234-123456789abc"


def _write_session(d, sid, working_dir, updated_at, title="t", mtime=None):
    d.mkdir(parents=True, exist_ok=True)
    f = d / f"{sid}.json"
    f.write_text(json.dumps({
        "id": sid, "title": title, "working_dir": working_dir,
        "updated_at": updated_at, "status": "done", "messages": [],
    }), encoding="utf-8")
    if mtime is not None:
        os.utime(f, (mtime, mtime))
    return f


def _fake_jcode(monkeypatch, stdout="", stderr="", returncode=0):
    calls = []

    def fake_run(argv, **kwargs):
        calls.append((argv, kwargs))
        return SimpleNamespace(stdout=stdout, stderr=stderr, returncode=returncode)

    monkeypatch.setattr(worker.shutil, "which", lambda name: name + ".exe" if name == "jcode" else name)
    monkeypatch.setattr(worker, "run_proc", fake_run)
    return calls


def _run(**kw):
    return worker.run_claude(worker.Task(**kw), x_token=worker.SECRET_TOKEN)


def test_jcode_sid_re():
    for sid in (J1, J2, J3):
        assert worker.JCODE_SID_RE.match(sid)
    for bad in (UUID, "session_x_1_abc", J1 + "; rm", "../" + J1):
        assert not worker.JCODE_SID_RE.match(bad)


def test_list_jcode_sessions(tmp_path, monkeypatch):
    d = tmp_path / "jsessions"
    monkeypatch.setattr(worker, "JCODE_DIR", d)
    w = str(tmp_path / "w")
    _write_session(d, J1, w, "2026-12-24T01:00:00.000000000Z", title="old\nline2", mtime=1000)
    _write_session(d, J2, w, "2026-12-24T03:00:00.252304400Z", title="new", mtime=3000)
    _write_session(d, J3, str(tmp_path / "other"), "2026-12-24T02:00:00Z", title="", mtime=2000)
    (d / f"{J1}.bak").write_text("{}", encoding="utf-8")
    (d / f"{J2}.journal.jsonl").write_text("{}\n", encoding="utf-8")
    (d / "session_broken_1_0000000000000000.json").write_text("{broken", encoding="utf-8")

    out = worker.list_jcode_sessions(w)
    assert [s["id"] for s in out] == [J2, J1]
    assert [s["title"] for s in out] == ["new", "old line2"]
    assert all(s["cwd"] == w and s["app"] is False for s in out)
    assert all(re.fullmatch(r"\d\d-\d\d \d\d:\d\d", s["mtime"]) for s in out)

    # 경로 표기 차이(대소문자, 끝 구분자)는 같은 폴더로 본다
    assert [s["id"] for s in worker.list_jcode_sessions(w.upper() + os.sep)] == [J2, J1]

    everything = worker.list_jcode_sessions(None)
    assert [s["id"] for s in everything] == [J2, J3, J1]
    assert everything[1]["title"] == "(제목 없음)"
    assert [s["id"] for s in worker.list_jcode_sessions(w, limit=1)] == [J2]

    monkeypatch.setattr(worker, "JCODE_DIR", tmp_path / "missing")
    assert worker.list_jcode_sessions(w) == []


def test_sessions_endpoint_jcode(tmp_path, monkeypatch):
    d = tmp_path / "jsessions"
    monkeypatch.setattr(worker, "JCODE_DIR", d)
    w = str(tmp_path / "w")
    _write_session(d, J1, w, "2026-12-24T01:00:00Z")
    _write_session(d, J3, str(tmp_path / "other"), "2026-12-24T02:00:00Z")

    r = worker.sessions(worker.SessionsReq(cwd=w, agent="jcode"), x_token=worker.SECRET_TOKEN)
    assert r["agent"] == "jcode" and r["cwd"] == w
    assert [s["id"] for s in r["sessions"]] == [J1]

    r = worker.sessions(worker.SessionsReq(cwd=w, agent="jcode", all=True), x_token=worker.SECRET_TOKEN)
    assert [s["id"] for s in r["sessions"]] == [J3, J1]

    monkeypatch.setattr(worker, "AGENT", "jcode")  # 요청에 agent가 없으면 .env의 AGENT
    r = worker.sessions(worker.SessionsReq(cwd=w), x_token=worker.SECRET_TOKEN)
    assert r["agent"] == "jcode" and [s["id"] for s in r["sessions"]] == [J1]


def test_run_jcode_new_and_resume(tmp_path, monkeypatch):
    calls = _fake_jcode(monkeypatch, stdout=json.dumps({"session_id": J2, "text": " hi \n"}))

    data = _run(prompt="안녕 & \"x\"", cwd=str(tmp_path), session_id="new", agent="jcode")
    assert calls[0][0] == ["jcode.exe", "run", "--json", "--", "안녕 & \"x\""]
    assert calls[0][1]["cwd"] == str(tmp_path)
    assert calls[0][1]["stdin"] == worker.subprocess.DEVNULL
    assert data == {"ok": True, "output": "hi", "cwd": str(tmp_path), "session_id": J2, "agent": "jcode"}

    data = _run(prompt="p", cwd=str(tmp_path), session_id=J1, agent="jcode")
    assert calls[1][0] == ["jcode.exe", "run", "--json", "--resume", J1, "--", "p"]
    assert data["session_id"] == J2  # 결과의 session_id 우선


def test_run_jcode_latest_session(tmp_path, monkeypatch):
    d = tmp_path / "jsessions"
    monkeypatch.setattr(worker, "JCODE_DIR", d)
    w = str(tmp_path)
    _write_session(d, J1, w, "2026-12-24T01:00:00Z")
    _write_session(d, J2, w, "2026-12-24T03:00:00Z")
    calls = _fake_jcode(monkeypatch, stdout=json.dumps({"session_id": J2, "text": "ok"}))

    data = _run(prompt="p", cwd=w, agent="jcode")
    assert calls[0][0] == ["jcode.exe", "run", "--json", "--resume", J2, "--", "p"]
    assert data["session_id"] == J2

    monkeypatch.setattr(worker, "JCODE_DIR", tmp_path / "empty")
    _run(prompt="p", cwd=w, agent="jcode")
    assert calls[1][0] == ["jcode.exe", "run", "--json", "--", "p"]


def test_run_session_id_checked_per_agent(tmp_path, monkeypatch):
    calls = _fake_jcode(monkeypatch)
    for agent, sid in (("jcode", UUID), ("jcode", J1 + " x"), ("claude", J1)):
        data = _run(prompt="p", cwd=str(tmp_path), session_id=sid, agent=agent)
        assert data["ok"] is False and data["output"] == "잘못된 세션 ID" and data["session_id"] is None
    assert calls == []


def test_run_jcode_prompt_limit(tmp_path, monkeypatch):
    calls = _fake_jcode(monkeypatch, stdout=json.dumps({"session_id": J1, "text": "ok"}))
    data = _run(prompt="x" * 30001, cwd=str(tmp_path), session_id="new", agent="jcode")
    assert data["ok"] is False
    assert data["output"] == "프롬프트가 너무 깁니다 (jcode 최대 30,000자)"
    assert calls == []

    data = _run(prompt="x" * 30000, cwd=str(tmp_path), session_id="new", agent="jcode")
    assert data["ok"] is True and len(calls) == 1


def test_run_jcode_missing_session(tmp_path, monkeypatch):
    _fake_jcode(monkeypatch, stderr=f"Error: No session found matching '{J1}'", returncode=1)
    data = _run(prompt="p", cwd=str(tmp_path), session_id=J1, agent="jcode")
    assert data["ok"] is False
    assert data["output"] == "세션을 찾을 수 없음. 새 대화로 다시 보내세요"
    assert data["session_id"] is None


def test_run_jcode_non_json(tmp_path, monkeypatch):
    _fake_jcode(monkeypatch, stdout="plain", stderr="warn", returncode=2)
    data = _run(prompt="p", cwd=str(tmp_path), session_id=J1, agent="jcode")
    assert data["ok"] is False
    assert data["output"] == "plainwarn"
    assert data["session_id"] == J1


def test_run_agent_defaults_to_env(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "AGENT", "jcode")
    calls = _fake_jcode(monkeypatch, stdout=json.dumps({"session_id": J1, "text": "ok"}))
    data = _run(prompt="p", cwd=str(tmp_path), session_id="new")
    assert calls[0][0][0] == "jcode.exe" and data["agent"] == "jcode"

    data = _run(prompt="p", cwd=str(tmp_path), session_id="new", agent="claude")
    assert calls[1][0][0] == "claude" and data["agent"] == "claude"


def test_list_projects_includes_jcode(tmp_path, monkeypatch):
    proj = tmp_path / "proj"
    proj.mkdir()
    monkeypatch.setattr(worker, "PROJECTS_DIR", proj)
    d = tmp_path / "jsessions"
    monkeypatch.setattr(worker, "JCODE_DIR", d)

    rc = tmp_path / "rc"
    (rc / ".git").mkdir(parents=True)
    rj = tmp_path / "rj"
    (rj / ".git").mkdir(parents=True)
    plain = tmp_path / "plain"
    plain.mkdir()

    folder = proj / "a"
    folder.mkdir()
    f = folder / "s.jsonl"
    f.write_text(json.dumps({"type": "user", "cwd": str(rc)}) + "\n", encoding="utf-8")
    os.utime(f, (2000, 2000))
    _write_session(d, J1, str(rj), "2026-12-24T01:00:00Z", mtime=3000)
    _write_session(d, J2, str(plain), "2026-12-24T01:00:00Z", mtime=4000)  # git 아님
    _write_session(d, J3, str(rc), "2026-12-24T01:00:00Z", mtime=1000)  # 중복

    assert worker.list_projects() == [str(rj), str(rc)]
