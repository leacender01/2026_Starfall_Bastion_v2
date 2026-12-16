"""Shared low-level utilities and guardrails for Starfall Bastion v2."""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
from typing import Any, Optional, Union

TOOLS_DIR: Path = Path(__file__).resolve().parent
PACK_ROOT: Path = TOOLS_DIR.parent
FACTORY_ROOT: Path = PACK_ROOT.parent.parent if PACK_ROOT.parent.name == "packs" else PACK_ROOT
LEGACY_PACK_ROOT: Path = FACTORY_ROOT / "packs" / "2026_Starfall_Bastion"
_CREATE_NO_WINDOW: int = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def configure_utf8_stdio() -> None:
    import sys
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            try:
                stream.reconfigure(encoding="utf-8", errors="replace")
            except Exception:
                pass


def win_long_path(path: Union[str, os.PathLike[str]]) -> str:
    raw = os.fspath(path)
    if os.name != "nt":
        return raw
    if raw.startswith("\\\\?\\") or raw.startswith("\\\\.\\"):
        return raw
    abs_path = os.path.abspath(raw)
    if abs_path.startswith("\\\\"):
        return "\\\\?\\UNC\\" + abs_path[2:]
    return "\\\\?\\" + abs_path


def ensure_dir(path: Union[str, os.PathLike[str]]) -> Path:
    os.makedirs(win_long_path(path), exist_ok=True)
    return Path(os.path.abspath(os.fspath(path)))


def get_tool_cache_dir(pack_dir: Path = PACK_ROOT) -> Path:
    return ensure_dir(pack_dir / "tools" / ".cache")


def read_utf8(path: Union[str, os.PathLike[str]]) -> str:
    with open(win_long_path(path), "r", encoding="utf-8") as fh:
        return fh.read()


def write_utf8(path: Union[str, os.PathLike[str]], content: str, newline: str = "\n") -> Path:
    abs_target = os.path.abspath(os.fspath(path))
    parent = os.path.dirname(abs_target)
    if parent:
        ensure_dir(parent)
    with open(win_long_path(abs_target), "w", encoding="utf-8", newline=newline) as fh:
        fh.write(content)
    return Path(abs_target)


def read_json_utf8(path: Union[str, os.PathLike[str]]) -> Any:
    return json.loads(read_utf8(path))


def write_json_utf8(path: Union[str, os.PathLike[str]], data: Any, indent: int = 2) -> Path:
    payload = json.dumps(data, ensure_ascii=False, indent=indent) + "\n"
    return write_utf8(path, payload)


def copy_file_long(src: Union[str, os.PathLike[str]], dst: Union[str, os.PathLike[str]]) -> None:
    import shutil
    ensure_dir(Path(dst).parent)
    shutil.copy2(win_long_path(src), win_long_path(dst))


def compute_sha1(path: Union[str, os.PathLike[str]]) -> str:
    h = hashlib.sha1()
    with open(win_long_path(path), "rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest().lower()


def compute_sha256(path: Union[str, os.PathLike[str]]) -> str:
    h = hashlib.sha256()
    with open(win_long_path(path), "rb") as fh:
        for chunk in iter(lambda: fh.read(262144), b""):
            h.update(chunk)
    return h.hexdigest().lower()


def compute_sha512(path: Union[str, os.PathLike[str]]) -> str:
    h = hashlib.sha512()
    with open(win_long_path(path), "rb") as fh:
        for chunk in iter(lambda: fh.read(262144), b""):
            h.update(chunk)
    return h.hexdigest().lower()


def load_charter_and_verify_lock(pack_dir: Union[str, os.PathLike[str]]) -> dict[str, Any]:
    charter_path = Path(os.path.abspath(os.fspath(pack_dir))) / "00_pack_charter.json"
    if not os.path.isfile(win_long_path(charter_path)):
        raise FileNotFoundError(f"Pack charter not found: {charter_path}")
    charter = read_json_utf8(charter_path)
    if not isinstance(charter, dict):
        raise ValueError(f"Invalid charter format in {charter_path}")
    if charter.get("charter_locked") is not True:
        raise PermissionError(f"Charter lock is NOT enabled in {charter_path}")
    return charter


def find_jdk21_bin(tool_name: str = "javac") -> str:
    exe = f"{tool_name}.exe" if os.name == "nt" else tool_name
    candidates: list[Path] = []
    java_home = os.environ.get("JAVA_HOME", "").strip()
    if java_home:
        rel_file = Path(java_home) / "release"
        if os.path.isfile(win_long_path(rel_file)) and 'JAVA_VERSION="21' in read_utf8(rel_file):
            candidates.append(Path(java_home) / "bin" / exe)

    localappdata = os.environ.get("LOCALAPPDATA", "").strip()
    if localappdata:
        candidates.append(Path(localappdata) / "Programs" / "EclipseAdoptium" / "jdk-21" / "bin" / exe)
    for prog_root in ("C:\\Program Files\\Eclipse Adoptium", "C:\\Program Files\\Java", "C:\\Program Files\\Microsoft"):
        if os.path.isdir(win_long_path(prog_root)):
            for d in sorted(Path(prog_root).glob("jdk-21*")):
                candidates.append(d / "bin" / exe)

    for c in candidates:
        if os.path.isfile(win_long_path(c)):
            return str(c)

    raise FileNotFoundError(f"JDK 21 {exe} not found. Install EclipseAdoptium jdk-21 or set JAVA_HOME.")
