"""Stage compiler for Starfall Bastion v2: builds 03_instance/{server,client} from 01_blueprint."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import sys
from typing import Any, Sequence

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from update_classes import NEOFORGE_VERSION, compute_server_update_info  # noqa: E402
from utils import (  # noqa: E402
    FACTORY_ROOT,
    LEGACY_PACK_ROOT,
    PACK_ROOT,
    configure_utf8_stdio,
    copy_file_long,
    ensure_dir,
    load_charter_and_verify_lock,
    read_json_utf8,
    win_long_path,
    write_json_utf8,
)

CLIENT_ONLY_PREFIXES = (
    "resourcepacks/",
    "shaderpacks/",
    "config/defaultoptions/",
    "config/defaultoptions-common.toml",
    "config/fancymenu/",
)


def compute_client_mods_fingerprint(pack_dir: Path) -> str:
    mods_raw = read_json_utf8(pack_dir / "01_blueprint" / "mod_list.json").get("mods", [])
    lines: list[str] = []
    for m in mods_raw:
        if not isinstance(m, dict):
            continue
        side = str(m.get("side") or "both").lower()
        if side not in ("both", "client"):
            continue
        h = str(m.get("sha1") or m.get("sha512") or "").lower()
        lines.append(f"{m.get('slug') or ''}:{m.get('filename') or ''}:{h}")
    return hashlib.sha256("\n".join(sorted(lines)).encode("utf-8")).hexdigest().lower()


def _locate_local_mod_jar(filename: str) -> Path | None:
    core_jar = PACK_ROOT / "core_mod" / "dist" / filename
    if os.path.isfile(win_long_path(core_jar)):
        return core_jar
    search_dirs = [
        FACTORY_ROOT / "_engine" / "_mod_cache",
        LEGACY_PACK_ROOT / "03_instance" / "server" / "mods",
        LEGACY_PACK_ROOT / "03_instance" / "client" / "mods",
    ]
    for d in search_dirs:
        cand = d / filename
        if os.path.isfile(win_long_path(cand)):
            return cand
    return None


def _sync_manual_overrides(pack_dir: Path, server_dir: Path, client_dir: Path) -> dict[str, int]:
    mo_dir = pack_dir / "01_blueprint" / "manual_overrides"
    counts = {"server": 0, "client": 0}
    if not os.path.isdir(win_long_path(mo_dir)):
        return counts

    # Purge stale kubejs directory if ever present
    for side_dir in (server_dir, client_dir):
        kjs = side_dir / "kubejs"
        if os.path.isdir(win_long_path(kjs)):
            shutil.rmtree(win_long_path(kjs), ignore_errors=True)

    for root, _, files in os.walk(win_long_path(mo_dir)):
        for fn in sorted(files):
            src = Path(root) / fn
            rel = os.path.relpath(src, win_long_path(mo_dir)).replace("\\", "/")
            low = rel.lower()
            if low.startswith("kubejs/") or fn == "playerrevive.json":
                continue
            copy_file_long(src, client_dir / rel)
            counts["client"] += 1
            if not low.startswith(CLIENT_ONLY_PREFIXES):
                copy_file_long(src, server_dir / rel)
                counts["server"] += 1
    return counts


def _sync_mods(pack_dir: Path, server_dir: Path, client_dir: Path, *, copy_3p_mods: bool) -> dict[str, int]:
    ml = read_json_utf8(pack_dir / "01_blueprint" / "mod_list.json")
    s_mods = ensure_dir(server_dir / "mods")
    c_mods = ensure_dir(client_dir / "mods")
    expected_s: set[str] = set()
    expected_c: set[str] = set()
    copied = 0
    for m in ml.get("mods", []):
        if not isinstance(m, dict):
            continue
        fn = str(m.get("filename") or "")
        side = str(m.get("side") or "both").lower()
        is_local = str(m.get("source") or "") == "local"
        if side in ("both", "server"):
            expected_s.add(fn)
        if side in ("both", "client"):
            expected_c.add(fn)
        if is_local or copy_3p_mods:
            src = _locate_local_mod_jar(fn)
            if src is not None:
                if side in ("both", "server"):
                    copy_file_long(src, s_mods / fn)
                    copied += 1
                if side in ("both", "client"):
                    copy_file_long(src, c_mods / fn)
                    copied += 1

    # Purge obsolete jars
    for d, exp in ((s_mods, expected_s), (c_mods, expected_c)):
        for jf in d.glob("*.jar"):
            if jf.name not in exp:
                os.remove(win_long_path(jf))
    return {"server_expected": len(expected_s), "client_expected": len(expected_c), "copied": copied}


def build_pack(*, copy_3p_mods: bool = False) -> dict[str, Any]:
    charter = load_charter_and_verify_lock(PACK_ROOT)
    version = str(charter["version"])
    repo = str(charter.get("github_repo") or "leacender01/2026_Starfall_Bastion_v2")

    server_dir = ensure_dir(PACK_ROOT / "03_instance" / "server")
    client_dir = ensure_dir(PACK_ROOT / "03_instance" / "client")
    ov_counts = _sync_manual_overrides(PACK_ROOT, server_dir, client_dir)
    mod_stats = _sync_mods(PACK_ROOT, server_dir, client_dir, copy_3p_mods=copy_3p_mods)

    updater_ps1 = TOOLS_DIR / "update_server.ps1"
    extra = [("tools/update_server.ps1", updater_ps1)] if os.path.isfile(win_long_path(updater_ps1)) else []
    upd = compute_server_update_info(server_dir, PACK_ROOT, NEOFORGE_VERSION, extra)

    meta = {
        "version": version,
        "github_repo": repo,
        "manifest_url": f"https://github.com/{repo}/releases/latest/download/manifest.json",
        "client_mods_fingerprint": compute_client_mods_fingerprint(PACK_ROOT),
        "server_hot_fingerprint": upd["server_hot_fingerprint"],
        "server_cold_fingerprint": upd["server_cold_fingerprint"],
    }
    write_json_utf8(server_dir / "config" / "starfall_build_meta.json", meta)
    write_json_utf8(client_dir / "config" / "starfall_build_meta.json", meta)

    return {
        "ok": True,
        "version": version,
        "overrides": ov_counts,
        "mods": mod_stats,
        "server_update_counts": upd["counts"],
    }


def main(argv: Sequence[str] | None = None) -> int:
    configure_utf8_stdio()
    parser = argparse.ArgumentParser(description="Build 03_instance/{server,client} from 01_blueprint.")
    parser.add_argument("--with-3p-mods", action="store_true", help="Also copy cached 3rd-party mod JARs into 03_instance/*/mods.")
    args = parser.parse_args(argv)
    res = build_pack(copy_3p_mods=args.with_3p_mods)
    print(f"[OK] build_pack: {json.dumps(res, ensure_ascii=False)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
