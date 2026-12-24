import json
from itertools import islice
import os
import re
import shutil
import subprocess
from datetime import datetime, timezone
from pathlib import Path
from typing import Literal
from dotenv import load_dotenv
from fastapi import FastAPI, Header, HTTPException
from pydantic import BaseModel

app = FastAPI()

load_dotenv(Path(__file__).resolve().parent / ".env.bot")
SECRET_TOKEN = os.environ["SECRET_TOKEN"]  # tg_bot.py와 동일
AGENT = os.environ.get("AGENT", "claude").strip().lower()  # 이 PC에서 프롬프트를 받을 도구: claude(기본) 또는 jcode. .env.bot의 AGENT
if AGENT not in ("claude", "jcode"):
    AGENT = "claude"
DEFAULT_CWD = str(Path(__file__).resolve().parent)  # 이 파일이 있는 저장소
ROOT = Path(DEFAULT_CWD).parent  # 프로젝트 폴더들이 모인 곳: /cd 이름 검색 범위
SKIP = {"node_modules", "__pycache__", ".venv", "venv"}
PROJECTS_DIR = Path.home() / ".claude" / "projects"   # Claude Code session store
APP_DATA_DIR = Path(os.environ["LOCALAPPDATA"]) / "Claude-Data" if os.environ.get("LOCALAPPDATA") else None  # Claude 데스크톱 앱 세션 기록
SID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
JCODE_DIR = Path.home() / ".jcode" / "sessions"
JCODE_SID_RE = re.compile(r"^session_[a-z]+_\d+_[0-9a-f]{16}$")


def _subdirs(p: Path) -> list[Path]:
    try:
        return sorted(d for d in p.iterdir() if d.is_dir() and not d.name.startswith(".") and d.name not in SKIP)
    except OSError:
        return []


def browse(cwd: str | None, arg: str = "") -> dict:
    """arg: 빈 값=현재 폴더, 경로(상대·절대·..)=그 폴더, 그 외=ROOT 아래 2단계에서 이름 검색."""
    base = Path(cwd or DEFAULT_CWD)
    target = (base / arg).resolve() if arg else base
    if not target.is_dir():
        q = arg.lower()
        hits = [d for d in _subdirs(ROOT) + [g for c in _subdirs(ROOT) for g in _subdirs(c)] if q in d.name.lower()]
        if len(hits) != 1:
            return {"ok": False, "cwd": str(base), "matches": [str(h) for h in hits[:30]]}
        target = hits[0]
    return {"ok": True, "cwd": str(target), "dirs": [d.name for d in _subdirs(target)]}

def app_titles() -> dict[str, str]:
    """Claude 데스크톱 앱 Code 탭 세션 기록에서 cli 세션 ID → 제목 매핑."""
    if APP_DATA_DIR is None or not APP_DATA_DIR.is_dir():
        return {}
    out = {}
    for f in APP_DATA_DIR.glob("*/claude-code-sessions/**/local_*.json"):
        try:
            with f.open(encoding="utf-8") as fh:
                data = json.load(fh)
        except Exception:
            continue
        if not isinstance(data, dict):
            continue
        title = data.get("title")
        if not isinstance(title, str) or not title:
            continue
        prior = data.get("priorCliSessionIds")
        ids = [data.get("cliSessionId"), data.get("lastAssistantCliSessionId")] + (prior if isinstance(prior, list) else [])
        for sid in ids:
            if isinstance(sid, str) and sid:
                out[sid] = title
    return out


def _session_info(f: Path, titles: dict) -> dict:
    title = ""
    cwd = ""
    try:
        lines = f.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError:
        lines = []
    for line in lines:
        try:
            obj = json.loads(line)
        except Exception:
            continue
        if not isinstance(obj, dict):
            continue
        if not cwd and isinstance(obj.get("cwd"), str) and obj["cwd"]:
            cwd = obj["cwd"]
        if title:
            continue
        if obj.get("type") != "user":
            continue
        content = (obj.get("message") or {}).get("content")
        text = None
        if isinstance(content, str):
            text = content
        elif isinstance(content, list):
            for b in content:
                if isinstance(b, dict) and b.get("type") == "text" and isinstance(b.get("text"), str):
                    text = b["text"]
                    break
        if text and text.strip() and not text.lstrip().startswith("<"):  # <local-command-caveat> 같은 시스템 삽입문 건너뜀
            title = text.strip().replace("\r", " ").replace("\n", " ")[:60]
    if f.stem in titles:
        title = titles[f.stem]
    return {
        "id": f.stem,
        "mtime": datetime.fromtimestamp(f.stat().st_mtime).strftime("%m-%d %H:%M"),
        "title": title or "(제목 없음)",
        "app": f.stem in titles,
        "cwd": cwd,
    }

def list_sessions(cwd: str, limit: int = 10) -> list[dict]:
    """cwd의 Claude Code 세션 목록: 최신 mtime 순, 첫 user 메시지로 제목 추출."""
    folder = PROJECTS_DIR / re.sub(r"[^A-Za-z0-9]", "-", cwd)  # 예: C:\a\b-c -> C--a-b-c
    if not folder.is_dir():
        return []
    titles = app_titles()
    files = sorted(folder.glob("*.jsonl"), key=lambda f: f.stat().st_mtime, reverse=True)[:limit]
    return [_session_info(f, titles) for f in files]

def list_all_sessions(limit: int = 15) -> list[dict]:
    """모든 폴더의 최근 세션 목록: 최신 mtime 순, cwd 없는 세션은 제외."""
    titles = app_titles()
    files = sorted((f for f in PROJECTS_DIR.glob("*/*.jsonl") if f.is_file()),
                   key=lambda f: f.stat().st_mtime, reverse=True)
    out = []
    for f in files:
        info = _session_info(f, titles)
        if not info["cwd"]:
            continue
        out.append(info)
        if len(out) >= limit:
            break
    return out

def list_jcode_sessions(cwd: str | None, limit: int = 10) -> list[dict]:
    """jcode 세션 목록: 최신 파일 mtime 순으로 읽어 updated_at 내림차순으로 반환."""
    files = []
    for f in JCODE_DIR.glob("*.json"):
        try:
            files.append((f.stat().st_mtime, f))
        except OSError:
            continue
    files.sort(key=lambda x: x[0], reverse=True)
    norm_cwd = os.path.normcase(os.path.normpath(cwd)) if cwd is not None else None
    kept = []
    last_mtime = None
    for file_mtime, f in files:
        if len(kept) >= limit and file_mtime != last_mtime:
            break
        # shortcut: files can be MBs, stops after limit by mtime; switch to session-metadata sqlite if listing gets slow
        try:
            with f.open(encoding="utf-8") as fh:
                data = json.load(fh)
        except Exception:
            continue
        if not isinstance(data, dict) or not isinstance(data.get("id"), str):
            continue
        working_dir = data.get("working_dir") if isinstance(data.get("working_dir"), str) else ""
        if norm_cwd is not None:
            if not working_dir or os.path.normcase(os.path.normpath(working_dir)) != norm_cwd:
                continue
        updated_at = data.get("updated_at") if isinstance(data.get("updated_at"), str) else ""
        try:
            dt = datetime.strptime(updated_at[:19], "%Y-%m-%dT%H:%M:%S").replace(tzinfo=timezone.utc).astimezone()
        except Exception:
            dt = datetime.fromtimestamp(file_mtime)
        title = data.get("title") if isinstance(data.get("title"), str) else ""
        title = title.replace("\r", " ").replace("\n", " ").strip()[:60]
        kept.append((updated_at, {
            "id": data["id"],
            "mtime": dt.strftime("%m-%d %H:%M"),
            "title": title or "(제목 없음)",
            "app": False,
            "cwd": working_dir,
        }))
        last_mtime = file_mtime
    kept.sort(key=lambda x: x[0], reverse=True)
    return [info for _, info in kept[:limit]]


def list_projects(limit: int = 15) -> list[str]:
    """최근 세션 파일의 cwd 중 git 저장소인 폴더를 최신 mtime 순으로."""
    try:
        folders = [d for d in PROJECTS_DIR.iterdir() if d.is_dir()]
    except OSError:
        return []
    found = []
    for folder in folders:
        files = sorted(folder.glob("*.jsonl"), key=lambda f: f.stat().st_mtime, reverse=True)
        if not files:
            continue
        f = files[0]
        try:
            with f.open(encoding="utf-8", errors="replace") as fh:
                lines = list(islice(fh, 300))  # 세션 파일이 수 MB일 수 있어 앞부분만
        except OSError:
            continue
        cwd = None
        for line in lines:
            try:
                obj = json.loads(line)
            except Exception:
                continue
            if isinstance(obj, dict) and isinstance(obj.get("cwd"), str) and obj["cwd"]:
                cwd = obj["cwd"]
                break
        if not cwd:
            continue
        p = Path(cwd)
        if p.is_dir() and (p / ".git").exists():  # worktree는 .git이 파일
            found.append((f.stat().st_mtime, cwd))
    for f in JCODE_DIR.glob("*.json"):
        try:
            mtime = f.stat().st_mtime
            with f.open(encoding="utf-8") as fh:
                data = json.load(fh)
        except Exception:
            continue
        if not isinstance(data, dict):
            continue
        cwd = data.get("working_dir")
        if not isinstance(cwd, str) or not cwd:
            continue
        p = Path(cwd)
        if p.is_dir() and (p / ".git").exists():
            found.append((mtime, cwd))
    found.sort(key=lambda x: x[0], reverse=True)
    out = []
    for _, cwd in found:
        if cwd not in out:
            out.append(cwd)
            if len(out) >= limit:
                break
    return out

class Browse(BaseModel):
    cwd: str | None = None
    arg: str = ""

@app.post("/ls")
def ls(b: Browse, x_token: str = Header(default="")):
    if x_token != SECRET_TOKEN:
        raise HTTPException(status_code=403, detail="Unauthorized")
    return browse(b.cwd, b.arg)

class SessionsReq(BaseModel):
    cwd: str | None = None
    all: bool = False
    agent: Literal["claude", "jcode"] | None = None

@app.post("/sessions")
def sessions(b: SessionsReq, x_token: str = Header(default="")):
    if x_token != SECRET_TOKEN:
        raise HTTPException(status_code=403, detail="Unauthorized")
    work_dir = b.cwd or DEFAULT_CWD
    agent = b.agent or AGENT
    if agent == "jcode":
        return {"cwd": work_dir, "sessions": list_jcode_sessions(None if b.all else work_dir), "agent": "jcode"}
    if b.all:
        return {"cwd": work_dir, "sessions": list_all_sessions(), "agent": agent}
    return {"cwd": work_dir, "sessions": list_sessions(work_dir), "agent": agent}

class Empty(BaseModel):
    pass

@app.post("/projects")
def projects(e: Empty | None = None, x_token: str = Header(default="")):
    if x_token != SECRET_TOKEN:
        raise HTTPException(status_code=403, detail="Unauthorized")
    return {"projects": list_projects()}

class Task(BaseModel):
    prompt: str
    cwd: str | None = None
    session_id: str | None = None
    agent: Literal["claude", "jcode"] | None = None

@app.post("/run")
def run_claude(task: Task, x_token: str = Header(default="")):
    if x_token != SECRET_TOKEN:
        raise HTTPException(status_code=403, detail="Unauthorized")

    work_dir = task.cwd or DEFAULT_CWD
    agent = task.agent or AGENT
    if agent == "jcode":
        if len(task.prompt) > 30000:
            return {"ok": False, "output": "프롬프트가 너무 깁니다 (jcode 최대 30,000자)", "cwd": work_dir, "session_id": None, "agent": "jcode"}
        if task.session_id is not None and task.session_id != "new" and not JCODE_SID_RE.match(task.session_id):
            return {"ok": False, "output": "잘못된 세션 ID", "cwd": work_dir, "session_id": None, "agent": "jcode"}
        jcode = shutil.which("jcode")
        if not jcode:
            return {"ok": False, "output": "jcode 실행 파일을 찾을 수 없음", "cwd": work_dir, "session_id": None, "agent": "jcode"}
        if task.session_id == "new":
            resume_id = None
        elif task.session_id:
            resume_id = task.session_id
        else:
            latest = list_jcode_sessions(work_dir, 1)
            resume_id = latest[0]["id"] if latest else None
        argv = [jcode, "run", "--json"]
        if resume_id:
            argv += ["--resume", resume_id]
        argv += ["--", task.prompt]
        try:
            # shortcut: 프롬프트를 인자로 넘겨 Windows 명령줄 한도(약 32,000자)가 있음, 더 길어지면 다른 전달 방식으로
            result = subprocess.run(
                argv,
                stdin=subprocess.DEVNULL,
                cwd=work_dir,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=1800,  # 30분 타임아웃
            )
            try:
                d = json.loads(result.stdout or "")
            except Exception:
                d = None
            if isinstance(d, dict):
                return {
                    "ok": result.returncode == 0,
                    "output": (d.get("text") or "").strip() or "(출력 없음)",
                    "cwd": work_dir,
                    "session_id": d.get("session_id") or resume_id,
                    "agent": "jcode",
                }
            output = ((result.stdout or "") + (result.stderr or "")).strip()
            if "No session found matching" in output:
                return {"ok": False, "output": "세션을 찾을 수 없음. 새 대화로 다시 보내세요", "cwd": work_dir, "session_id": None, "agent": "jcode"}
            return {
                "ok": result.returncode == 0,
                "output": output or "(출력 없음)",
                "cwd": work_dir,
                "session_id": resume_id,
                "agent": "jcode",
            }
        except subprocess.TimeoutExpired:
            return {"ok": False, "output": "시간 초과 (30분)", "cwd": work_dir, "session_id": None, "agent": "jcode"}
        except Exception as e:
            return {"ok": False, "output": f"실행 에러: {e}", "cwd": work_dir, "session_id": None, "agent": "jcode"}
    if task.session_id and task.session_id != "new" and not SID_RE.match(task.session_id):
        return {"ok": False, "output": "잘못된 세션 ID", "cwd": work_dir, "session_id": None, "agent": agent}
    claude = shutil.which("claude")
    if not claude:
        return {"ok": False, "output": "claude 실행 파일을 찾을 수 없음", "agent": agent}

    argv = [claude, "-p", "--output-format", "json"]
    if task.session_id == "new":
        resume_id = None  # 새 대화 시작
    elif task.session_id:
        resume_id = task.session_id  # 지정 세션 이어가기
    else:
        latest = list_sessions(work_dir, 1)  # 기본: 그 폴더의 최근 세션에 이어가기
        resume_id = latest[0]["id"] if latest else None
    if resume_id:
        argv += ["--resume", resume_id]
    try:
        # 프롬프트는 stdin으로: claude.CMD 같은 배치 파일 인자로 넘기면 cmd 메타문자로 명령 주입 가능
        result = subprocess.run(
            argv,
            input=task.prompt,
            cwd=work_dir,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=1800,  # 30분 타임아웃
        )
        try:
            d = json.loads(result.stdout or "")
        except Exception:
            d = None
        if isinstance(d, dict):
            return {
                "ok": not d.get("is_error"),
                "output": (d.get("result") or "").strip() or "(출력 없음)",
                "cwd": work_dir,
                "session_id": d.get("session_id") or resume_id,
                "agent": agent,
            }
        output = ((result.stdout or "") + (result.stderr or "")).strip()
        if "No conversation found" in output:
            return {
                "ok": False,
                "output": "세션을 찾을 수 없음. 새 대화로 다시 보내세요",
                "cwd": work_dir,
                "session_id": None,
                "agent": agent,
            }
        return {
            "ok": result.returncode == 0,
            "output": output or "(출력 없음)",
            "cwd": work_dir,
            "session_id": resume_id,
            "agent": agent,
        }
    except subprocess.TimeoutExpired:
        return {"ok": False, "output": "시간 초과 (30분)", "cwd": work_dir, "session_id": resume_id, "agent": agent}
    except Exception as e:
        return {"ok": False, "output": f"실행 에러: {e}", "cwd": work_dir, "session_id": resume_id, "agent": agent}