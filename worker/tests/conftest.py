import os

import pytest

os.environ.setdefault("SECRET_TOKEN", "test")  # worker import 전에 필요
os.environ["AGENT"] = "claude"  # 이 PC의 .env.bot 값이 테스트에 섞이지 않게

import worker


@pytest.fixture(autouse=True)
def _isolate_jcode(tmp_path, monkeypatch):
    """실제 ~/.jcode/sessions를 읽지 않게: 테스트마다 빈 폴더로."""
    monkeypatch.setattr(worker, "JCODE_DIR", tmp_path / "jcode-sessions", raising=False)


@pytest.fixture(autouse=True)
def _root_is_tmp(tmp_path, monkeypatch):
    """테스트 작업 폴더(tmp_path)를 허용 범위로."""
    monkeypatch.setattr(worker, "ROOT", tmp_path.resolve())
