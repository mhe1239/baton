import threading
import time

import pytest
from fastapi import HTTPException

import worker

SID = "12345678-1234-1234-1234-123456789abc"
TOK = worker.SECRET_TOKEN


def _wait_done(job_id, timeout=5):
    end = time.time() + timeout
    while time.time() < end:
        job = worker.get_job(job_id, x_token=TOK)
        if job["status"] == "done":
            return job
        time.sleep(0.01)
    raise AssertionError("job did not finish")


def _blocking_run(monkeypatch, result=None, exc=None):
    """가짜 _run: gate가 열릴 때까지 대기."""
    gate = threading.Event()
    started = threading.Event()

    def fake(task, agent, work_dir):
        started.set()
        gate.wait(5)
        if exc:
            raise exc
        return result or {"ok": True, "output": "out", "cwd": work_dir, "session_id": task.session_id, "agent": agent}

    monkeypatch.setattr(worker, "_run", fake)
    return gate, started


def test_job_runs_and_returns_result(tmp_path, monkeypatch):
    gate, started = _blocking_run(monkeypatch)
    data = worker.create_job(worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID), x_token=TOK)
    assert data["ok"] is True and isinstance(data["job_id"], str)
    started.wait(5)
    assert worker.get_job(data["job_id"], x_token=TOK) == {"status": "running", "result": None}
    gate.set()
    job = _wait_done(data["job_id"])
    assert job["result"]["ok"] is True and job["result"]["output"] == "out"
    assert job["result"]["session_id"] == SID


def test_job_same_session_busy(tmp_path, monkeypatch):
    gate, started = _blocking_run(monkeypatch)
    first = worker.create_job(worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID), x_token=TOK)
    started.wait(5)
    busy = worker.create_job(worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID), x_token=TOK)
    assert busy["ok"] is False and busy["busy"] is True and "job_id" not in busy
    gate.set()
    _wait_done(first["job_id"])
    again = worker.create_job(worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID), x_token=TOK)
    assert again["ok"] is True
    _wait_done(again["job_id"])


def test_job_exception_releases_lock(tmp_path, monkeypatch):
    gate, _ = _blocking_run(monkeypatch, exc=RuntimeError("boom"))
    gate.set()
    data = worker.create_job(worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID), x_token=TOK)
    job = _wait_done(data["job_id"])
    assert job["result"]["ok"] is False
    gate2, _ = _blocking_run(monkeypatch)
    gate2.set()
    again = worker.create_job(worker.Task(prompt="p", cwd=str(tmp_path), session_id=SID), x_token=TOK)
    assert again["ok"] is True
    _wait_done(again["job_id"])


def test_job_outside_root(tmp_path, monkeypatch):
    inside = tmp_path / "proj"
    inside.mkdir()
    monkeypatch.setattr(worker, "ROOT", inside.resolve())
    data = worker.create_job(worker.Task(prompt="p", cwd=str(tmp_path), session_id="new"), x_token=TOK)
    assert data["ok"] is False and "job_id" not in data


def test_job_unknown_id_404():
    with pytest.raises(HTTPException) as e:
        worker.get_job("nope", x_token=TOK)
    assert e.value.status_code == 404


def test_jobs_bad_token_403(tmp_path):
    with pytest.raises(HTTPException) as e:
        worker.create_job(worker.Task(prompt="p", cwd=str(tmp_path)), x_token="bad")
    assert e.value.status_code == 403
    with pytest.raises(HTTPException) as e:
        worker.get_job("x", x_token="bad")
    assert e.value.status_code == 403


def test_jobs_keep_at_most_200(tmp_path, monkeypatch):
    gate, _ = _blocking_run(monkeypatch)
    gate.set()
    ids = []
    for _ in range(205):
        d = worker.create_job(worker.Task(prompt="p", cwd=str(tmp_path), session_id="new"), x_token=TOK)
        ids.append(d["job_id"])
        _wait_done(d["job_id"])
    assert len(worker._jobs) <= 200
    assert worker.get_job(ids[-1], x_token=TOK)["status"] == "done"
