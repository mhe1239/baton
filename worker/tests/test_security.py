import json
import threading
from types import SimpleNamespace

import worker

SID = "12345678-1234-1234-1234-123456789abc"
J1 = "session_buffalo_1798077750649_2ff663d6ff2618f7"


def _fake(monkeypatch, fn=None):
    calls = []

    def fake_run(argv, **kwargs):
        calls.append(argv)
        if fn:
            fn()
        return SimpleNamespace(stdout=json.dumps({"result": "r", "text": "t"}), stderr="", returncode=0)

    monkeypatch.setattr(worker.shutil, "which", lambda name: name + ".exe" if name == "jcode" else name)
    monkeypatch.setattr(worker, "run_proc", fake_run)
    return calls


def test_run_rejects_cwd_outside_root(tmp_path, monkeypatch):
    calls = _fake(monkeypatch)
    inside = tmp_path / "proj"
    inside.mkdir()
    monkeypatch.setattr(worker, "ROOT", inside.resolve())
    for cwd in (str(tmp_path), str(inside / ".." / "x"), str(tmp_path / "proj-evil")):
        data = worker.run_claude(worker.Task(prompt="p", cwd=cwd, session_id="new"), x_token=worker.SECRET_TOKEN)
        assert data["ok"] is False and data["output"] == "허용된 작업 폴더가 아님"
    assert calls == []

    data = worker.run_claude(worker.Task(prompt="p", cwd=str(inside), session_id="new"), x_token=worker.SECRET_TOKEN)
    assert data["ok"] is True and len(calls) == 1


def test_browse_stays_inside_root(tmp_path, monkeypatch):
    inside = tmp_path / "proj"
    (inside / "a").mkdir(parents=True)
    monkeypatch.setattr(worker, "ROOT", inside.resolve())
    assert worker.browse(str(inside), "a")["ok"] is True
    assert worker.browse(str(inside), "..")["ok"] is False


def test_same_session_runs_once_at_a_time(tmp_path, monkeypatch):
    started, release = threading.Event(), threading.Event()

    def block():
        started.set()
        release.wait(5)

    calls = _fake(monkeypatch, block)
    results = {}
    t = threading.Thread(target=lambda: results.setdefault("first", worker.run_claude(
        worker.Task(prompt="p", cwd=str(tmp_path), session_id=J1, agent="jcode"), x_token=worker.SECRET_TOKEN)))
    t.start()
    assert started.wait(5)

    busy = worker.run_claude(worker.Task(prompt="p", cwd=str(tmp_path), session_id=J1, agent="jcode"), x_token=worker.SECRET_TOKEN)
    assert busy["ok"] is False and busy.get("busy") is True and busy["output"] == "이 세션은 이미 실행 중입니다"

    # 다른 세션, 새 세션은 막지 않는다
    monkeypatch.setattr(worker, "run_proc", lambda argv, **k: SimpleNamespace(stdout="{}", stderr="", returncode=0))
    assert worker.run_claude(worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID), x_token=worker.SECRET_TOKEN)["ok"] is True
    assert worker.run_claude(worker.Task(prompt="p", cwd=str(tmp_path), session_id="new", agent="jcode"), x_token=worker.SECRET_TOKEN)["ok"] is True

    release.set()
    t.join(5)
    assert results["first"]["ok"] is True
    # 끝나면 다시 실행 가능
    assert worker.run_claude(worker.Task(prompt="p", cwd=str(tmp_path), session_id=J1, agent="jcode"), x_token=worker.SECRET_TOKEN)["ok"] is True


def test_session_id_trailing_newline_rejected(tmp_path, monkeypatch):
    calls = _fake(monkeypatch)
    for agent, sid in (("claude", SID + "\n"), ("jcode", J1 + "\n")):
        data = worker.run_claude(worker.Task(prompt="p", cwd=str(tmp_path), session_id=sid, agent=agent), x_token=worker.SECRET_TOKEN)
        assert data["output"] == "잘못된 세션 ID"
    assert calls == []


def test_latest_request_waits_for_running_new(tmp_path, monkeypatch):
    started, release = threading.Event(), threading.Event()

    def block():
        started.set()
        release.wait(5)

    _fake(monkeypatch, block)
    t = threading.Thread(target=lambda: worker.run_claude(
        worker.Task(prompt="p", cwd=str(tmp_path), session_id="new", agent="jcode"), x_token=worker.SECRET_TOKEN))
    t.start()
    assert started.wait(5)
    for sid in (None, "new"):
        data = worker.run_claude(worker.Task(prompt="p", cwd=str(tmp_path), session_id=sid, agent="jcode"), x_token=worker.SECRET_TOKEN)
        assert data["busy"] is True and data["output"] == "이 폴더에서 이미 실행 중입니다"
    release.set()
    t.join(5)


def test_jcode_must_be_exe(tmp_path, monkeypatch):
    calls = _fake(monkeypatch)
    monkeypatch.setattr(worker.shutil, "which", lambda name: r"C:\shims\jcode.CMD")
    data = worker.run_claude(worker.Task(prompt="p & calc", cwd=str(tmp_path), session_id="new", agent="jcode"), x_token=worker.SECRET_TOKEN)
    assert data["ok"] is False and data["output"].startswith("jcode.exe가 아님")
    assert calls == []


def test_run_proc_io_and_timeout_kills_tree(tmp_path):
    import os
    import subprocess
    import sys
    import time

    r = worker.run_proc([sys.executable, "-c", "import sys; print(sys.stdin.read().upper())"], input="한글 ok")
    assert r.returncode == 0 and r.stdout.strip() == "한글 OK"

    pid_file = tmp_path / "child.pid"
    child = f"import os,time; open(r'{pid_file}','w').write(str(os.getpid())); time.sleep(60)"
    parent = f"import subprocess,sys; subprocess.run([sys.executable,'-c',{child!r}])"
    t0 = time.time()
    try:
        worker.run_proc([sys.executable, "-c", parent], stdin=subprocess.DEVNULL, timeout=3)
        assert False, "timeout expected"
    except subprocess.TimeoutExpired:
        pass
    assert time.time() - t0 < 30
    pid = int(pid_file.read_text())
    time.sleep(0.5)
    if os.name == "nt":
        out = subprocess.run(["tasklist", "/FI", f"PID eq {pid}", "/NH"], capture_output=True, text=True).stdout
        assert str(pid) not in out, "손자 프로세스가 남아 있음"
