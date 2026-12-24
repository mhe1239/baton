import json
from itertools import islice
import os
import re
import shutil
import subprocess
import threading
import uuid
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
# 프로젝트 폴더들이 모인 곳: 작업 폴더는 이 아래로만 허용, /cd 이름 검색 범위. 기본: baton 저장소가 있는 폴더
ROOT = Path(os.environ.get("PROJECTS_ROOT") or Path(__file__).resolve().parents[2]).resolve()
DEFAULT_CWD = str(ROOT)
SKIP = {"node_modules", "__pycache__", ".venv", "venv"}
PROJECTS_DIR = Path.home() / ".claude" / "projects"   # Claude Code session store
APP_DATA_DIR = Path(os.environ["LOCALAPPDATA"]) / "Claude-Data" if os.environ.get("LOCALAPPDATA") else None  # Claude 데스크톱 앱 세션 기록
SID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
JCODE_DIR = Path.home() / ".jcode" / "sessions"
JCODE_SID_RE = re.compile(r"^session_[a-z]+_\d+_[0-9a-f]{16}$")


CONTEXT_WINDOW = int(os.environ.get("CONTEXT_WINDOW") or 400000)  # 토큰. 30% 이상이면 /jobs가 새 세션으로 잇는다
HANDOFF_REQUEST = (
    "이 대화를 새 세션에서 이어 가려고 합니다. 도구를 쓰거나 파일을 고치지 말고, 인계 요약만 3,000자 안으로 답하세요. "
    "목표, 결정한 것과 이유, 끝난 일, 남은 일, 관련 파일 경로, 사용자가 정한 제한을 넣으세요."
)
HANDOFF_MARK = "[baton 인계] 아래는 이전 세션의 요약입니다. 위 요청을 처리할 때 참고하세요."


def _strip_handoff(text: str) -> str:
    """사용자가 보낸 문장만 남긴다. 기록에는 줄바꿈이 \\r\\n일 수 있다."""
    return re.split(r"(?:\r?\n){2}" + re.escape(HANDOFF_MARK), text, maxsplit=1)[0]


def _subdirs(p: Path) -> list[Path]:
    try:
        return sorted(d for d in p.iterdir() if d.is_dir() and not d.name.startswith(".") and d.name not in SKIP)
    except OSError:
        return []


def inside_root(path: str | Path) -> bool:
    try:
        return Path(path).resolve().is_relative_to(ROOT)
    except (OSError, ValueError):
        return False


_locks: dict = {}
_locks_guard = threading.Lock()


def try_lock(key: str):
    """세션별 잠금: 같은 세션을 동시에 실행하면 대화 기록 한쪽이 사라짐(jcode에서 확인)."""
    with _locks_guard:
        lock = _locks.setdefault(key, threading.Lock())
    return lock if lock.acquire(blocking=False) else None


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
    if not inside_root(target):
        return {"ok": False, "cwd": str(base), "matches": []}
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


# 스킬·사용자 명령의 기록. /clear 같은 내장 명령은 <command-name>이 먼저 온다.
COMMAND_RE = re.compile(
    r"\s*<command-message>.*?</command-message>\s*<command-name>(.*?)</command-name>"
    r"(?:\s*<command-args>(.*)</command-args>)?\s*", re.S)


PASTE_RE = re.compile(r"</?pasted_content\b[^>]*>\n?")


def _is_inserted(text: str) -> bool:
    """<system-reminder>, <local-command-caveat> 같은 시스템 삽입문. 사용자가 붙여넣은 글은 아니다."""
    text = text.lstrip()
    return text.startswith("<") and not text.startswith("<pasted_content")


def _text_of(obj: dict) -> tuple[str, str] | None:
    """파싱된 jsonl 줄에서 user/assistant 텍스트를 꺼낸다. 시스템 삽입문·빈 텍스트는 None."""
    typ = obj.get("type")
    if typ not in ("user", "assistant"):
        return None
    if obj.get("isMeta") or obj.get("isCompactSummary"):  # 스킬 본문, 압축 요약: Claude Code가 넣은 줄
        return None
    msg = obj.get("message")
    content = msg.get("content") if isinstance(msg, dict) else None
    text = None
    if isinstance(content, str):
        text = content
    elif isinstance(content, list):
        for b in content:
            if isinstance(b, dict) and b.get("type") == "text" and isinstance(b.get("text"), str):
                text = b["text"]
                if typ == "assistant" or not _is_inserted(text):  # 질문 앞에 삽입문 블록이 올 수 있다
                    break
    if text is None or not text.strip():
        return None
    command = COMMAND_RE.fullmatch(text) if typ == "user" else None
    if command:
        text = f"{command[1]} {command[2] or ''}".strip()
    if typ == "assistant":
        return typ, text
    if _is_inserted(text):
        return None
    return typ, _strip_handoff(PASTE_RE.sub("", text))


def _session_info(f: Path, titles: dict) -> dict:
    title = ""
    cwd = ""
    preview = ""
    try:
        lines = f.read_text(encoding="utf-8", errors="replace").split("\n")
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
        parsed = _text_of(obj)
        if parsed is None:
            continue
        typ, text = parsed
        preview = text
        if not title and typ == "user":
            title = text.strip().replace("\r", " ").replace("\n", " ")[:60]
    if f.stem in titles:
        title = titles[f.stem]
    return {
        "id": f.stem,
        "mtime": datetime.fromtimestamp(f.stat().st_mtime).strftime("%m-%d %H:%M"),
        "title": title or "(제목 없음)",
        "app": f.stem in titles,
        "cwd": cwd,
        "preview": preview.replace("\n", " ").replace("\r", " ").strip()[:80],
    }


def _id_of(value) -> str:
    return value if isinstance(value, str) else ""


def claude_history(cwd: str, session_id: str, turns: int = 3) -> list[dict]:
    """Claude Code 세션 파일에서 최근 turns개의 user/assistant 쌍을 오래된 순으로."""
    f = PROJECTS_DIR / re.sub(r"[^A-Za-z0-9]", "-", cwd) / f"{session_id}.jsonl"
    try:
        lines = f.read_text(encoding="utf-8", errors="replace").split("\n")
    except OSError:
        return []
    pairs: list[dict] = []
    for line in lines:
        try:
            obj = json.loads(line)
        except Exception:
            continue
        if not isinstance(obj, dict):
            continue
        if obj.get("type") == "user":
            parsed = _text_of(obj)
            if parsed is not None:
                pairs.append({"user": parsed[1][:4000], "assistant": "", "id": _id_of(obj.get("uuid"))})
            continue
        if obj.get("type") == "assistant" and pairs:
            msg = obj.get("message")
            content = msg.get("content") if isinstance(msg, dict) else None
            text = None
            if isinstance(content, str):
                text = content
            elif isinstance(content, list):
                for b in content:
                    if isinstance(b, dict) and b.get("type") == "text" and isinstance(b.get("text"), str):
                        text = b["text"]  # 마지막 text 블록
            if text is not None and text.strip():
                pairs[-1]["assistant"] = text[:4000]
    return pairs[-turns:] if turns > 0 else []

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

def _jcode_human_text(msg: dict) -> str | None:
    if msg.get("role") != "user" or msg.get("display_role") == "system":
        return None
    content = msg.get("content")
    if not isinstance(content, list):
        return None
    if any(isinstance(b, dict) and b.get("type") == "tool_result" for b in content):
        return None
    for b in content:
        if isinstance(b, dict) and b.get("type") == "text" and isinstance(b.get("text"), str) and b["text"].strip():
            return None if b["text"].lstrip().startswith("<") else _strip_handoff(b["text"])
    return None


def _jcode_assistant_text(msg: dict) -> str | None:
    if msg.get("role") != "assistant":
        return None
    content = msg.get("content")
    if not isinstance(content, list):
        return None
    text = None
    for b in content:
        if isinstance(b, dict) and b.get("type") == "text" and isinstance(b.get("text"), str) and b["text"].strip():
            text = b["text"]
    return text


def _jcode_pairs(messages: list) -> list[dict]:
    pairs: list[dict] = []
    for msg in messages:
        if not isinstance(msg, dict):
            continue
        human = _jcode_human_text(msg)
        if human is not None:
            pairs.append({"user": human[:4000], "assistant": "", "id": _id_of(msg.get("id"))})
            continue
        assistant = _jcode_assistant_text(msg)
        if assistant is not None and pairs:
            pairs[-1]["assistant"] = assistant[:4000]
    return pairs


def jcode_history(session_id: str, turns: int = 3) -> list[dict]:
    """jcode 세션 파일에서 최근 turns개의 user/assistant 쌍을 오래된 순으로."""
    try:
        with (JCODE_DIR / f"{session_id}.json").open(encoding="utf-8") as fh:
            data = json.load(fh)
    except Exception:
        return []
    if not isinstance(data, dict) or not isinstance(data.get("messages"), list):
        return []
    pairs = _jcode_pairs(data["messages"])
    return pairs[-turns:] if turns > 0 else []


def last_question_id(agent: str, cwd: str, session_id: str | None) -> str:
    """세션에 기록된 마지막 질문의 ID. 새 세션이거나 모르면 빈 값."""
    sid = session_id or ""
    if agent == "jcode":
        turns = jcode_history(sid, 1) if JCODE_SID_RE.fullmatch(sid) else []
    else:
        turns = claude_history(cwd, sid, 1) if SID_RE.fullmatch(sid) else []
    return turns[0]["id"] if turns else ""


def _usage_tokens(usage) -> int:
    if not isinstance(usage, dict):
        return 0
    values = (usage.get(k) for k in ("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens"))
    return sum(v for v in values if isinstance(v, int))


def _jcode_journal(sid: str, seen: set) -> list[dict]:
    """세션 JSON에 아직 합쳐지지 않고 저널에만 있는 메시지. 저널이 없거나 깨졌으면 읽힌 만큼만."""
    try:
        lines = (JCODE_DIR / f"{sid}.journal.jsonl").read_text(encoding="utf-8", errors="replace").split("\n")
    except OSError:
        return []
    out = []
    for line in lines:
        try:
            added = json.loads(line)["append_messages"]
        except (ValueError, KeyError, TypeError):  # 쓰는 중인 줄, meta만 있는 줄
            continue
        if isinstance(added, list):
            out += [m for m in added if isinstance(m, dict) and _id_of(m.get("id")) not in seen]
    return out


def context_tokens(agent: str, cwd: str, session_id: str | None) -> int:
    """세션이 지금 쓰는 컨텍스트 토큰. 모르면 0."""
    sid = session_id or ""
    tokens = 0
    try:
        if agent == "jcode":
            if not JCODE_SID_RE.fullmatch(sid):
                return 0
            data = json.loads((JCODE_DIR / f"{sid}.json").read_text(encoding="utf-8"))
            seen = {_id_of(m.get("id")) for m in data["messages"]} - {""}
            for msg in data["messages"] + _jcode_journal(sid, seen):
                if msg.get("role") == "assistant":
                    tokens = _usage_tokens(msg.get("token_usage")) or tokens
            return tokens
        if not SID_RE.fullmatch(sid):
            return 0
        f = PROJECTS_DIR / re.sub(r"[^A-Za-z0-9]", "-", cwd) / f"{sid}.jsonl"
        for line in f.read_text(encoding="utf-8", errors="replace").split("\n"):
            try:
                obj = json.loads(line)
            except ValueError:
                continue
            if not isinstance(obj, dict) or obj.get("isSidechain"):
                continue
            if obj.get("subtype") == "compact_boundary":  # 압축 전 사용량은 지금 크기가 아니다
                tokens = 0
            elif obj.get("type") == "assistant" and isinstance(obj.get("message"), dict):
                tokens = _usage_tokens(obj["message"].get("usage")) or tokens  # 오류 줄(<synthetic>)은 사용량이 0
        return tokens
    except Exception:
        return 0


def _jcode_preview(messages: list) -> str:
    text = ""
    for msg in messages:
        if not isinstance(msg, dict):
            continue
        human = _jcode_human_text(msg)
        if human is not None:
            text = human
            continue
        assistant = _jcode_assistant_text(msg)
        if assistant is not None:
            text = assistant
    return text.replace("\r", " ").replace("\n", " ").strip()[:80]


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
        messages = data.get("messages")
        if not isinstance(messages, list):
            messages = []
        if HANDOFF_MARK in json.dumps(messages[:5], ensure_ascii=False):  # jcode 제목은 첫 질문을 잘라 만들어 구분 표시가 섞인다
            title = next((t for m in messages if isinstance(m, dict) and (t := _jcode_human_text(m))), title)
            title = title.replace("\r", " ").replace("\n", " ").strip()[:60]
        preview = _jcode_preview(messages)
        kept.append((updated_at, {
            "id": data["id"],
            "mtime": dt.strftime("%m-%d %H:%M"),
            "title": title or "(제목 없음)",
            "app": False,
            "cwd": working_dir,
            "preview": preview,
        }))
        last_mtime = file_mtime
    kept.sort(key=lambda x: x[0], reverse=True)
    return [info for _, info in kept[:limit]]


def main_repo(path: str) -> str:
    """작업 트리 경로면 .git 파일에서 본 저장소 경로를 찾아 반환, 아니면 그대로."""
    git = Path(path) / ".git"
    if git.is_dir():
        return path
    if not git.is_file():
        return path
    try:
        first = git.read_text(encoding="utf-8", errors="replace").splitlines()[0] if git.stat().st_size else ""
    except Exception:
        return path
    if not first.startswith("gitdir: "):
        return path
    g = Path(first[len("gitdir: "):].strip())
    if g.parent.name == "worktrees" and g.parent.parent.name == ".git":
        return str(g.parent.parent.parent)
    return path


def list_projects(limit: int = 15) -> list[str]:
    """최근 세션 파일의 cwd 중 git 저장소인 폴더를 최신 mtime 순으로."""
    try:
        folders = [d for d in PROJECTS_DIR.iterdir() if d.is_dir()]
    except OSError:
        folders = []  # claude를 안 써도 jcode 프로젝트는 보여 준다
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
            found.append((f.stat().st_mtime, main_repo(cwd)))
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
            found.append((mtime, main_repo(cwd)))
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
    limit: int | None = None  # 없으면 함수별 기본값(폴더 10, 전체 15)

@app.post("/sessions")
def sessions(b: SessionsReq, x_token: str = Header(default="")):
    if x_token != SECRET_TOKEN:
        raise HTTPException(status_code=403, detail="Unauthorized")
    work_dir = b.cwd or DEFAULT_CWD
    agent = b.agent or AGENT
    limit = max(1, min(50, b.limit or (15 if b.all and agent != "jcode" else 10)))
    if agent == "jcode":
        return {"cwd": work_dir, "sessions": list_jcode_sessions(None if b.all else work_dir, limit), "agent": "jcode"}
    if b.all:
        return {"cwd": work_dir, "sessions": list_all_sessions(limit), "agent": agent}
    return {"cwd": work_dir, "sessions": list_sessions(work_dir, limit), "agent": agent}


class HistoryReq(BaseModel):
    cwd: str
    session_id: str
    agent: Literal["claude", "jcode"] | None = None

@app.post("/history")
def history(b: HistoryReq, x_token: str = Header(default="")):
    if x_token != SECRET_TOKEN:
        raise HTTPException(status_code=403, detail="Unauthorized")
    agent = b.agent or AGENT
    if not inside_root(b.cwd):
        return {"turns": []}
    if agent == "jcode":
        if not JCODE_SID_RE.fullmatch(b.session_id):
            return {"turns": []}
        return {"turns": jcode_history(b.session_id)}
    if not SID_RE.fullmatch(b.session_id):
        return {"turns": []}
    return {"turns": claude_history(b.cwd, b.session_id)}

class Empty(BaseModel):
    pass

@app.post("/projects")
def projects(e: Empty | None = None, x_token: str = Header(default="")):
    if x_token != SECRET_TOKEN:
        raise HTTPException(status_code=403, detail="Unauthorized")
    return {"projects": list_projects(), "agent": AGENT}


def list_worktrees(cwd: str) -> list[dict]:
    git = shutil.which("git") or "git"
    try:
        result = run_proc([git, "-C", cwd, "worktree", "list", "--porcelain"], stdin=subprocess.DEVNULL, timeout=10)
    except Exception:
        return []
    if result.returncode != 0:
        return []
    out = []
    path = None
    branch = ""
    for line in (result.stdout or "").splitlines():
        if line.startswith("worktree "):
            if path is not None and inside_root(path):
                out.append({"path": path, "branch": branch})
            path = line[len("worktree "):]
            branch = ""
        elif line.startswith("branch refs/heads/"):
            branch = line[len("branch refs/heads/"):]
        elif line.strip() == "detached":
            branch = ""
    if path is not None and inside_root(path):
        out.append({"path": path, "branch": branch})
    return out


class CwdReq(BaseModel):
    cwd: str


@app.post("/worktrees")
def worktrees(b: CwdReq, x_token: str = Header(default="")):
    if x_token != SECRET_TOKEN:
        raise HTTPException(status_code=403, detail="Unauthorized")
    if not inside_root(b.cwd):
        return {"worktrees": []}
    return {"worktrees": list_worktrees(b.cwd)}

class Task(BaseModel):
    prompt: str
    cwd: str | None = None
    session_id: str | None = None
    agent: Literal["claude", "jcode"] | None = None

def _dir_key(agent: str, work_dir: str) -> str:
    return f"{agent}:dir:{os.path.normcase(str(Path(work_dir).resolve()))}"


def _acquire(task: Task, agent: str, work_dir: str) -> tuple[Task, list, dict | None]:
    held = []
    if task.session_id in (None, "new"):
        # 폴더 잠금: "new"가 만드는 세션을 뒤따른 "최근 세션" 요청이 동시에 이어받지 않게
        lock = try_lock(_dir_key(agent, work_dir))
        if lock is None:
            return task, held, {"ok": False, "output": "이 폴더에서 이미 실행 중입니다", "cwd": work_dir, "session_id": None, "agent": agent, "busy": True}
        held.append(lock)
    if task.session_id is None:  # 기본: 그 폴더의 최근 세션에 이어가기
        try:
            latest = (list_jcode_sessions if agent == "jcode" else list_sessions)(work_dir, 1)
        except BaseException:
            for held_lock in held:
                held_lock.release()
            raise
        task = task.model_copy(update={"session_id": latest[0]["id"] if latest else "new"})
    sid = task.session_id
    if sid != "new" and (SID_RE.fullmatch(sid) or JCODE_SID_RE.fullmatch(sid)):  # 잘못된 ID는 _run이 거절
        lock = try_lock(f"{agent}:{sid}")
        if lock is None:
            for held_lock in held:
                held_lock.release()
            return task, [], {"ok": False, "output": "이 세션은 이미 실행 중입니다", "cwd": work_dir, "session_id": sid, "agent": agent, "busy": True}
        held.append(lock)
    return task, held, None


@app.post("/run")
def run_claude(task: Task, x_token: str = Header(default="")):
    if x_token != SECRET_TOKEN:
        raise HTTPException(status_code=403, detail="Unauthorized")

    work_dir = task.cwd or DEFAULT_CWD
    agent = task.agent or AGENT
    if not inside_root(work_dir):
        return {"ok": False, "output": "허용된 작업 폴더가 아님", "cwd": work_dir, "session_id": None, "agent": agent}
    task, held, busy = _acquire(task, agent, work_dir)
    if busy is not None:
        return busy
    try:
        return _run(task, agent, work_dir)
    finally:
        for lock in held:
            lock.release()


def _run_job(task: Task, agent: str, work_dir: str, held: list, dir_held: bool) -> dict:
    """컨텍스트가 기준 창의 30% 이상이면 요약을 들고 새 세션에서, 아니면 그대로 실행한다. 새로 잡은 잠금은 held에 더한다."""
    if task.prompt.lstrip().startswith("/") or context_tokens(agent, work_dir, task.session_id) * 10 < CONTEXT_WINDOW * 3:
        return _run(task, agent, work_dir)
    if not dir_held:
        lock = try_lock(_dir_key(agent, work_dir))
        if lock is None:
            return _run(task, agent, work_dir)
        held.append(lock)
    summary = _run(task.model_copy(update={"prompt": HANDOFF_REQUEST}), agent, work_dir)
    prompt = f"{task.prompt}\n\n{HANDOFF_MARK}\n{summary['output']}"
    if not summary["ok"] or summary["output"] == "(출력 없음)" or (agent == "jcode" and len(prompt) > 30000):
        return _run(task, agent, work_dir)
    return _run(task.model_copy(update={"prompt": prompt, "session_id": "new"}), agent, work_dir)


_jobs: dict[str, dict] = {}
_jobs_guard = threading.Lock()


@app.post("/jobs")
def create_job(task: Task, x_token: str = Header(default="")):
    if x_token != SECRET_TOKEN:
        raise HTTPException(status_code=403, detail="Unauthorized")
    work_dir = task.cwd or DEFAULT_CWD
    agent = task.agent or AGENT
    if not inside_root(work_dir):
        return {"ok": False, "output": "허용된 작업 폴더가 아님", "cwd": work_dir, "session_id": None, "agent": agent}
    dir_held = task.session_id in (None, "new")  # _acquire가 폴더 잠금을 잡는 조건
    task, held, busy = _acquire(task, agent, work_dir)
    if busy is not None:
        return busy
    job_id = uuid.uuid4().hex
    with _jobs_guard:
        while len(_jobs) >= 200:
            oldest = next((jid for jid, j in _jobs.items() if j["status"] == "done"), None)
            if oldest is None:
                break
            del _jobs[oldest]
        _jobs[job_id] = {"status": "running", "result": None}

    def worker_thread():
        try:
            try:
                result = _run_job(task, agent, work_dir, held, dir_held)
            except Exception as e:
                result = {"ok": False, "output": f"실행 에러: {e}", "cwd": work_dir, "session_id": None, "agent": agent}
            with _jobs_guard:
                _jobs[job_id]["result"] = result
                _jobs[job_id]["status"] = "done"
        finally:
            for lock in held:
                lock.release()

    try:
        after = last_question_id(agent, work_dir, task.session_id)  # 실행이 새 질문을 기록하기 전에 읽는다
        threading.Thread(target=worker_thread, daemon=True).start()
    except BaseException:
        with _jobs_guard:
            _jobs.pop(job_id, None)
        for lock in held:
            lock.release()
        raise
    return {"ok": True, "job_id": job_id, "after": after}


@app.get("/jobs/{job_id}")
def get_job(job_id: str, x_token: str = Header(default="")):
    if x_token != SECRET_TOKEN:
        raise HTTPException(status_code=403, detail="Unauthorized")
    with _jobs_guard:
        job = _jobs.get(job_id)
        if job is None:
            raise HTTPException(status_code=404, detail="Not Found")
        return {"status": job["status"], "result": job["result"]}


def run_proc(argv: list[str], input: str | None = None, stdin=None, cwd: str | None = None, timeout: float = 1800):
    """subprocess.run과 같되, 시간 초과 시 프로세스 트리 전체를 종료한다 (claude.CMD → node가 남아 세션을 계속 쓰지 않게)."""
    p = subprocess.Popen(
        argv, cwd=cwd, stdin=subprocess.PIPE if input is not None else stdin,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, encoding="utf-8", errors="replace",
    )
    try:
        out, err = p.communicate(input, timeout=timeout)
    except subprocess.TimeoutExpired:
        if os.name == "nt":
            subprocess.run(["taskkill", "/T", "/F", "/PID", str(p.pid)], capture_output=True)
        else:
            p.kill()
        p.communicate()
        raise
    return subprocess.CompletedProcess(argv, p.returncode, out, err)


def _run(task: Task, agent: str, work_dir: str) -> dict:
    if agent == "jcode":
        if len(task.prompt) > 30000:
            return {"ok": False, "output": "프롬프트가 너무 깁니다 (jcode 최대 30,000자)", "cwd": work_dir, "session_id": None, "agent": "jcode"}
        if task.session_id is not None and task.session_id != "new" and not JCODE_SID_RE.fullmatch(task.session_id):
            return {"ok": False, "output": "잘못된 세션 ID", "cwd": work_dir, "session_id": None, "agent": "jcode"}
        jcode = shutil.which("jcode")
        if not jcode:
            return {"ok": False, "output": "jcode 실행 파일을 찾을 수 없음", "cwd": work_dir, "session_id": None, "agent": "jcode"}
        if not jcode.lower().endswith(".exe"):  # .cmd/.bat이면 프롬프트 인자가 cmd에 해석되어 명령 주입 가능
            return {"ok": False, "output": f"jcode.exe가 아님: {jcode}", "cwd": work_dir, "session_id": None, "agent": "jcode"}
        resume_id = None if task.session_id == "new" else task.session_id
        argv = [jcode, "run", "--json"]
        if resume_id:
            argv += ["--resume", resume_id]
        argv += ["--", task.prompt]
        try:
            # shortcut: 프롬프트를 인자로 넘겨 Windows 명령줄 한도(약 32,000자)가 있음, 더 길어지면 다른 전달 방식으로
            result = run_proc(
                argv,
                stdin=subprocess.DEVNULL,
                cwd=work_dir,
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
    if task.session_id and task.session_id != "new" and not SID_RE.fullmatch(task.session_id):
        return {"ok": False, "output": "잘못된 세션 ID", "cwd": work_dir, "session_id": None, "agent": agent}
    claude = shutil.which("claude")
    if not claude:
        return {"ok": False, "output": "claude 실행 파일을 찾을 수 없음", "agent": agent}

    argv = [claude, "-p", "--output-format", "json"]
    resume_id = None if task.session_id == "new" else task.session_id
    if resume_id:
        argv += ["--resume", resume_id]
    try:
        # 프롬프트는 stdin으로: claude.CMD 같은 배치 파일 인자로 넘기면 cmd 메타문자로 명령 주입 가능
        result = run_proc(
            argv,
            input=task.prompt,
            cwd=work_dir,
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