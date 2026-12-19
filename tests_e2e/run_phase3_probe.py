"""Isolated NeoForge 1.21.1 Phase 3 real-world server probe runner (3 seeds/modes + cold restart persistence)."""

from __future__ import annotations

import json
import os
from pathlib import Path
import queue
import shutil
import subprocess
import sys
import threading
import time
from typing import Any

PACK_ROOT = Path(__file__).resolve().parent.parent
TOOLS_DIR = PACK_ROOT / "tools"
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from build_pack import build_pack  # noqa: E402
from utils import (  # noqa: E402
    FACTORY_ROOT,
    LEGACY_PACK_ROOT,
    configure_utf8_stdio,
    copy_file_long,
    ensure_dir,
    find_jdk21_bin,
    read_json_utf8,
    win_long_path,
    write_json_utf8,
    write_utf8,
)

TMP_SERVER = PACK_ROOT / "tests_e2e" / "_tmp_phase3_server"
ARTIFACTS_DIR = PACK_ROOT / "tests_e2e" / "artifacts"
PROBE_PORT = 25584


def _locate_server_mod_jar(filename: str) -> Path:
    candidates = [
        PACK_ROOT / "core_mod" / "dist" / filename,
        FACTORY_ROOT / "_engine" / "_mod_cache" / filename,
        LEGACY_PACK_ROOT / "03_instance" / "server" / "mods" / filename,
        LEGACY_PACK_ROOT / "03_instance" / "client" / "mods" / filename,
    ]
    for c in candidates:
        if os.path.isfile(win_long_path(c)):
            return c
    raise FileNotFoundError(f"Server mod jar not found locally: {filename}")


def _remove_junction_safe(path: Path) -> None:
    if not os.path.exists(win_long_path(path)):
        return
    if os.name == "nt":
        subprocess.run(["cmd", "/c", "rmdir", str(path)], capture_output=True)
    if os.path.exists(win_long_path(path)):
        shutil.rmtree(win_long_path(path), ignore_errors=True)


def _create_junction(link_path: Path, target_path: Path) -> None:
    _remove_junction_safe(link_path)
    proc = subprocess.run(
        ["cmd", "/c", "mklink", "/J", str(link_path), str(target_path)],
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"Failed creating junction {link_path} -> {target_path}: {proc.stderr}")


def _provision_server(seed: str, *, wipe_world: bool) -> None:
    build_pack(copy_3p_mods=False)
    ensure_dir(TMP_SERVER)

    if wipe_world:
        for w in ("world", "world_nether", "world_the_end"):
            wp = TMP_SERVER / w
            if os.path.exists(win_long_path(wp)):
                shutil.rmtree(win_long_path(wp), ignore_errors=True)

    for rf in TMP_SERVER.glob("phase3_world_report_*.json"):
        os.remove(win_long_path(rf))

    legacy_libs = LEGACY_PACK_ROOT / "03_instance" / "server" / "libraries"
    if not os.path.isdir(win_long_path(legacy_libs)):
        raise FileNotFoundError(f"Legacy NeoForge libraries missing: {legacy_libs}")
    _create_junction(TMP_SERVER / "libraries", legacy_libs)

    mods_dir = ensure_dir(TMP_SERVER / "mods")
    ml = read_json_utf8(PACK_ROOT / "01_blueprint" / "mod_list.json")
    expected: set[str] = set()
    for m in ml.get("mods", []):
        if isinstance(m, dict) and str(m.get("side") or "both").lower() in ("both", "server"):
            fn = str(m["filename"])
            expected.add(fn)
            src = _locate_server_mod_jar(fn)
            dst = mods_dir / fn
            if not os.path.isfile(win_long_path(dst)) or os.path.getsize(win_long_path(dst)) != os.path.getsize(win_long_path(src)) or fn.startswith("starfall_bastion"):
                copy_file_long(src, dst)
    for existing in mods_dir.glob("*.jar"):
        if existing.name not in expected:
            os.remove(win_long_path(existing))

    srv_src = PACK_ROOT / "03_instance" / "server"
    for tree in ("config", "defaultconfigs", "tacz"):
        src_tree = srv_src / tree
        dst_tree = TMP_SERVER / tree
        if os.path.isdir(win_long_path(dst_tree)):
            shutil.rmtree(win_long_path(dst_tree), ignore_errors=True)
        if os.path.isdir(win_long_path(src_tree)):
            shutil.copytree(win_long_path(src_tree), win_long_path(dst_tree))

    write_utf8(TMP_SERVER / "eula.txt", "eula=true\n")
    write_utf8(TMP_SERVER / "user_jvm_args.txt", "-Xms4G\n-Xmx6G\n-XX:+UseG1GC\n-Dstarfall.probe=1\n")
    props = "\n".join([
        f"server-port={PROBE_PORT}",
        "online-mode=false",
        "spawn-protection=0",
        "max-tick-time=120000",
        "enforce-secure-profile=false",
        f"level-seed={seed}",
        "level-name=world",
        "motd=Starfall Bastion v2 Phase 3 Probe",
        "",
    ])
    write_utf8(TMP_SERVER / "server.properties", props)


def _run_server_stage(stage: str, *, boot_timeout_s: int = 300, test_timeout_s: int = 240) -> dict[str, Any]:
    java_exe = find_jdk21_bin("java")
    cmd = [
        java_exe,
        "@user_jvm_args.txt",
        "@libraries/net/neoforged/neoforge/21.1.268/win_args.txt",
        "nogui",
    ]
    proc = subprocess.Popen(
        cmd,
        cwd=str(TMP_SERVER),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
    )
    q: queue.Queue[str | None] = queue.Queue()

    def _reader() -> None:
        assert proc.stdout is not None
        try:
            for line in proc.stdout:
                q.put(line.rstrip("\r\n"))
        finally:
            q.put(None)

    t = threading.Thread(target=_reader, daemon=True)
    t.start()

    lines: list[str] = []
    t0 = time.perf_counter()
    try:
        done_seen = False
        deadline = time.perf_counter() + boot_timeout_s
        while time.perf_counter() < deadline:
            if proc.poll() is not None:
                raise RuntimeError(f"Server exited prematurely ({proc.returncode}) during boot. Tail:\n" + "\n".join(lines[-30:]))
            try:
                ln = q.get(timeout=0.5)
            except queue.Empty:
                continue
            if ln is None:
                break
            lines.append(ln)
            if "Done (" in ln and "! For help" in ln:
                done_seen = True
                break
        if not done_seen:
            raise TimeoutError(f"Server did not reach Done within {boot_timeout_s}s")

        assert proc.stdin is not None
        proc.stdin.write(f"starfall selftest phase3 {stage}\n")
        proc.stdin.flush()

        selftest_done = False
        st_deadline = time.perf_counter() + test_timeout_s
        while time.perf_counter() < st_deadline:
            try:
                ln = q.get(timeout=0.5)
            except queue.Empty:
                continue
            if ln is None:
                break
            lines.append(ln)
            if "[SELFTEST_PASS]" in ln or "[SELFTEST_FAIL]" in ln:
                selftest_done = True
                break

        proc.stdin.write("save-all\n")
        proc.stdin.flush()
        time.sleep(1.0)
        proc.stdin.write("stop\n")
        proc.stdin.flush()
        try:
            proc.wait(timeout=60)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=15)

        report_path = TMP_SERVER / f"phase3_world_report_{stage}.json"
        report = read_json_utf8(report_path) if os.path.isfile(win_long_path(report_path)) else {"allPass": False, "error": "missing report"}
        bad_lines = [
            ln for ln in lines
            if ("starfall_bastion" in ln and ("MixinApplyError" in ln or "Error loading mod" in ln or "Failed to load mod" in ln))
            or ("com.starfall.bastion" in ln and ("Exception" in ln or "ERROR" in ln) and "Selftest" not in ln)
        ]
        return {
            "stage": stage,
            "ok": bool(selftest_done and report.get("allPass") and len(bad_lines) == 0),
            "elapsed_s": round(time.perf_counter() - t0, 2),
            "bad_lines": bad_lines[:20],
            "report": report,
        }
    finally:
        if proc.poll() is None:
            proc.kill()
            try:
                proc.wait(timeout=10)
            except Exception:
                pass


def main() -> int:
    configure_utf8_stdio()
    ensure_dir(ARTIFACTS_DIR)
    stages_res: list[dict[str, Any]] = []
    all_ok = True
    try:
        print("[PROBE] Provisioning Phase 3 PLAINS server (seed=1042001)...")
        _provision_server("1042001", wipe_world=True)
        res_p1 = _run_server_stage("plains_part1")
        stages_res.append(res_p1)
        print(f"[STAGE plains_part1] ok={res_p1['ok']} bad_lines={len(res_p1['bad_lines'])} elapsed={res_p1['elapsed_s']}s")
        if not res_p1["ok"]:
            all_ok = False

        print("[PROBE] Running cold-restart persistence stage (plains_part2_restart)...")
        res_p2 = _run_server_stage("plains_part2_restart")
        stages_res.append(res_p2)
        print(f"[STAGE plains_part2_restart] ok={res_p2['ok']} bad_lines={len(res_p2['bad_lines'])} elapsed={res_p2['elapsed_s']}s")
        if not res_p2["ok"]:
            all_ok = False

        for stage, seed in (("mountain", "3042007"), ("sea", "5042009")):
            print(f"[PROBE] Provisioning Phase 3 {stage.upper()} server (seed={seed})...")
            _provision_server(seed, wipe_world=True)
            res = _run_server_stage(stage)
            stages_res.append(res)
            print(f"[STAGE {stage}] ok={res['ok']} bad_lines={len(res['bad_lines'])} elapsed={res['elapsed_s']}s")
            if not res["ok"]:
                all_ok = False
    finally:
        _remove_junction_safe(TMP_SERVER / "libraries")

    summary = {"ok": all_ok, "stages": stages_res}
    out_path = ARTIFACTS_DIR / "phase3_probe_summary.json"
    write_json_utf8(out_path, summary)
    print(f"[PROBE_DONE] ok={all_ok} summary={out_path}")
    return 0 if all_ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
