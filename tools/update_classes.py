"""Live-server update classes (hot / cold / client) and server fingerprints for Starfall Bastion v2."""

from __future__ import annotations

import fnmatch
import hashlib
import os
from pathlib import Path
from typing import Any, Iterable

from utils import compute_sha256, read_json_utf8, win_long_path

TOOLS_DIR = Path(__file__).resolve().parent
RULES_PATH = TOOLS_DIR / "update_classes.json"

MANAGED_OVERRIDE_TREES: tuple[str, ...] = (
    "config",
    "datapacks",
    "defaultconfigs",
    "resourcepacks",
    "shaderpacks",
    "tacz",
)

SERVER_SKIP_PREFIXES: tuple[str, ...] = (
    "config/defaultoptions/",
    "config/defaultoptions-common.toml",
    "config/fancymenu/",
    "resourcepacks/",
    "shaderpacks/",
)

RUNTIME_OUTPUT_PREFIXES: tuple[str, ...] = (
    "config/spark/",
)

PRESERVE_USER_RELPATHS: set[str] = {
    "config/defaultoptions/keybindings.txt",
    "config/defaultoptions/options.txt",
}

NEOFORGE_VERSION = "21.1.268"


def is_ignored_override(rel_posix: str, side: str) -> bool:
    low = rel_posix.lower()
    name = os.path.basename(low)
    if (
        (name == "options.txt" and low not in PRESERVE_USER_RELPATHS)
        or low == "config/defaultoptions/keybinds.txt"
        or name.endswith(".bak")
        or name.endswith(".tmp")
        or name.startswith("_verify_")
        or low.startswith(("mods/", "saves/", "world/", "logs/", "screenshots/", "xaero", "kubejs/"))
        or low.startswith(RUNTIME_OUTPUT_PREFIXES)
    ):
        return True
    if side == "server" and low.startswith(SERVER_SKIP_PREFIXES):
        return True
    return False


def gather_override_files(instance_dir: Path, side: str, overrides_src: Path) -> list[tuple[str, Path]]:
    items: list[tuple[str, Path]] = []
    for tree in MANAGED_OVERRIDE_TREES:
        root_tree = instance_dir / tree
        if not os.path.isdir(win_long_path(root_tree)):
            continue
        for root, _, files in os.walk(win_long_path(root_tree)):
            for fn in sorted(files):
                abs_p = Path(root) / fn
                rel_posix = os.path.relpath(abs_p, win_long_path(instance_dir)).replace("\\", "/")
                if is_ignored_override(rel_posix, side):
                    continue
                if tree == "tacz" and not os.path.isfile(win_long_path(overrides_src / rel_posix)):
                    continue
                items.append((rel_posix, abs_p))
    return sorted(items, key=lambda x: x[0])


def load_rules(path: Path = RULES_PATH) -> dict[str, Any]:
    data = read_json_utf8(path)
    for key in ("hot", "client", "ignore", "hot_prune_dirs"):
        if not isinstance(data.get(key), list):
            raise ValueError(f"{path.name}: '{key}' must be a list")
    data.setdefault("cold", [])
    return data


def _match(rel_low: str, patterns: Iterable[str]) -> bool:
    return any(fnmatch.fnmatchcase(rel_low, p.lower()) for p in patterns)


def classify(rel_posix: str, rules: dict[str, Any]) -> str:
    low = rel_posix.replace("\\", "/").lower()
    if _match(low, rules["ignore"]):
        return "ignore"
    if _match(low, rules["client"]):
        return "client"
    if _match(low, rules.get("cold") or ()):
        return "cold"
    if _match(low, rules["hot"]):
        return "hot"
    return "cold"


def _fp(lines: list[str]) -> str:
    return hashlib.sha256("\n".join(sorted(lines)).encode("utf-8")).hexdigest().lower()


def server_mod_lines(pack_dir: Path) -> list[str]:
    mods_raw = read_json_utf8(pack_dir / "01_blueprint" / "mod_list.json").get("mods", [])
    out: list[str] = []
    for m in mods_raw:
        if not isinstance(m, dict):
            continue
        if str(m.get("side") or "both").lower() not in ("both", "server"):
            continue
        out.append(f"mod:{m.get('filename') or ''}:{str(m.get('sha1') or m.get('sha512') or '').lower()}")
    return out


def server_mod_filenames(pack_dir: Path) -> list[str]:
    return sorted(line.split(":", 2)[1] for line in server_mod_lines(pack_dir))


def compute_server_update_info(
    server_dir: Path,
    pack_dir: Path,
    neoforge_version: str = NEOFORGE_VERSION,
    extra_entries: Iterable[tuple[str, Path]] = (),
) -> dict[str, Any]:
    rules = load_rules()
    overrides_src = pack_dir / "01_blueprint" / "manual_overrides"
    entries = list(gather_override_files(server_dir, "server", overrides_src))
    for rel, path in extra_entries:
        rel_n = rel.replace("\\", "/")
        if os.path.isfile(win_long_path(path)) and all(r != rel_n for r, _ in entries):
            entries.append((rel_n, path))

    server_files: dict[str, dict[str, str]] = {}
    hot_lines: list[str] = []
    cold_lines: list[str] = [f"neoforge:{neoforge_version}"] + server_mod_lines(pack_dir)
    counts = {"hot": 0, "cold": 0, "client": 0, "ignore": 0}

    for rel, path in sorted(entries, key=lambda x: x[0]):
        cls = classify(rel, rules)
        counts[cls] += 1
        if cls in ("ignore", "client"):
            continue
        sha = compute_sha256(path)
        server_files[rel] = {"class": cls, "sha256": sha}
        (hot_lines if cls == "hot" else cold_lines).append(f"{rel}:{sha}")

    return {
        "server_files": server_files,
        "server_hot_fingerprint": _fp(hot_lines),
        "server_cold_fingerprint": _fp(cold_lines),
        "hot_prune_dirs": list(rules["hot_prune_dirs"]),
        "server_mod_filenames": server_mod_filenames(pack_dir),
        "counts": counts,
    }
