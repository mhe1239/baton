import json
import os
import re
from pathlib import Path
from types import SimpleNamespace

import pytest
from fastapi import HTTPException

import worker

TOK = worker.SECRET_TOKEN


def _repo(path: Path) -> Path:
    (path / ".git").mkdir(parents=True)
    return path


def _worktree(path: Path, main: Path, name: str) -> Path:
    path.mkdir(parents=True)
    (path / ".git").write_text(f"gitdir: {main.as_posix()}/.git/worktrees/{name}\n", encoding="utf-8")
    return path


def test_main_repo_dir(tmp_path):
    repo = _repo(tmp_path / "repo")
    assert Path(worker.main_repo(str(repo))) == repo


def test_main_repo_worktree_file(tmp_path):
    repo = _repo(tmp_path / "repo")
    wt = _worktree(tmp_path / "wt1", repo, "wt1")
    assert Path(worker.main_repo(str(wt))) == repo


@pytest.mark.parametrize("content", ["", "garbage", "gitdir: C:/x/not-a-worktree-path"])
def test_main_repo_broken_file(tmp_path, content):
    wt = tmp_path / "wt"
    wt.mkdir()
    (wt / ".git").write_text(content, encoding="utf-8")
    assert worker.main_repo(str(wt)) == str(wt)


def _claude_session(projects_dir: Path, cwd: Path, sid: str, mtime: int):
    folder = projects_dir / re.sub(r"[^A-Za-z0-9]", "-", str(cwd))
    folder.mkdir(parents=True, exist_ok=True)
    f = folder / f"{sid}.jsonl"
    f.write_text(json.dumps({"type": "user", "cwd": str(cwd), "message": {"content": "hi"}}) + "\n", encoding="utf-8")
    os.utime(f, (mtime, mtime))


def test_list_projects_groups_worktree(tmp_path, monkeypatch):
    projects_dir = tmp_path / "claude-projects"
    monkeypatch.setattr(worker, "PROJECTS_DIR", projects_dir)
    repo = _repo(tmp_path / "repo")
    wt = _worktree(tmp_path / "wt1", repo, "wt1")
    other = _repo(tmp_path / "other")
    _claude_session(projects_dir, repo, "aaaaaaaa-0000-0000-0000-000000000001", 1000)
    _claude_session(projects_dir, wt, "aaaaaaaa-0000-0000-0000-000000000002", 3000)
    _claude_session(projects_dir, other, "aaaaaaaa-0000-0000-0000-000000000003", 2000)
    assert [Path(p) for p in worker.list_projects()] == [repo, other]


def test_list_worktrees_parses_porcelain(tmp_path, monkeypatch):
    outside = (tmp_path.parent / "outside-x").as_posix()
    root = tmp_path.as_posix()
    porcelain = (
        f"worktree {root}/repo\nHEAD aaa\nbranch refs/heads/main\n\n"
        f"worktree {root}/wt1\nHEAD bbb\nbranch refs/heads/feat/x\n\n"
        f"worktree {root}/wt2\nHEAD ccc\ndetached\n\n"
        f"worktree {outside}\nHEAD ddd\nbranch refs/heads/o\n\n"
    )
    calls = []

    def fake_run(argv, **kwargs):
        calls.append(argv)
        return SimpleNamespace(stdout=porcelain, stderr="", returncode=0)

    monkeypatch.setattr(worker, "run_proc", fake_run)
    out = worker.list_worktrees(str(tmp_path / "repo"))
    assert [(Path(w["path"]), w["branch"]) for w in out] == [
        (tmp_path / "repo", "main"),
        (tmp_path / "wt1", "feat/x"),
        (tmp_path / "wt2", ""),
    ]
    assert calls and calls[0][-3:] == ["worktree", "list", "--porcelain"]


def test_list_worktrees_git_failure_empty(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "run_proc", lambda argv, **kw: SimpleNamespace(stdout="", stderr="fatal", returncode=128))
    assert worker.list_worktrees(str(tmp_path)) == []


def test_worktrees_endpoint_outside_root_and_token(tmp_path, monkeypatch):
    called = []
    monkeypatch.setattr(worker, "run_proc", lambda argv, **kw: called.append(argv))
    data = worker.worktrees(worker.CwdReq(cwd=str(tmp_path.parent)), x_token=TOK)
    assert data == {"worktrees": []} and called == []
    with pytest.raises(HTTPException) as e:
        worker.worktrees(worker.CwdReq(cwd=str(tmp_path)), x_token="bad")
    assert e.value.status_code == 403


def test_projects_includes_agent(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "PROJECTS_DIR", tmp_path / "none")
    monkeypatch.setattr(worker, "AGENT", "jcode")
    assert worker.projects(None, x_token=TOK) == {"projects": [], "agent": "jcode"}


def test_list_projects_without_claude_folder(tmp_path, monkeypatch):
    monkeypatch.setattr(worker, "PROJECTS_DIR", tmp_path / "none")
    repo = tmp_path / "repo"
    (repo / ".git").mkdir(parents=True)
    worker.JCODE_DIR.mkdir(parents=True, exist_ok=True)
    (worker.JCODE_DIR / "s.json").write_text(json.dumps({"working_dir": str(repo)}), encoding="utf-8")
    assert worker.list_projects() == [str(repo)]
