"""Isolated NeoForge 1.21.1 Phase 0 real-world server probe runner (3 seeds + cold restart persistence)."""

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
    read_utf8,
    win_long_path,
    write_json_utf8,
    write_utf8,
)

TMP_SERVER = PACK_ROOT / "tests_e2e" / "_tmp_phase0_server"
ARTIFACTS_DIR = PACK_ROOT / "tests_e2e" / "artifacts"
PROBE_PORT = 25581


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
        # rmdir removes NTFS directory junction without deleting target contents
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

    # Refresh reports
    for rf in TMP_SERVER.glob("phase0_world_report_*.json"):
        os.remove(win_long_path(rf))

    # Junction libraries from read-only legacy server instance
    legacy_libs = LEGACY_PACK_ROOT / "03_instance" / "server" / "libraries"
    if not os.path.isdir(win_long_path(legacy_libs)):
        raise FileNotFoundError(f"Legacy NeoForge libraries missing: {legacy_libs}")
    _create_junction(TMP_SERVER / "libraries", legacy_libs)

    # Copy strictly v2 server/both mods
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

    # Sync server overrides cleanly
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
        "motd=Starfall Bastion v2 Phase 0 Probe",
        "",
    ])
    write_utf8(TMP_SERVER / "server.properties", props)


def _run_server_stage(stage: str, *, boot_timeout_s: int = 300) -> dict[str, Any]:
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
        # 1. Wait for server Done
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

        # 2. Run selftest command
        assert proc.stdin is not None
        proc.stdin.write(f"starfall selftest phase0 {stage}\n")
        proc.stdin.flush()

        selftest_done = False
        st_deadline = time.perf_counter() + 90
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
        if not selftest_done:
            raise TimeoutError(f"Selftest '{stage}' did not emit result within 90s. Tail:\n" + "\n".join(lines[-30:]))

        # 3. Clean /stop
        proc.stdin.write("stop\n")
        proc.stdin.flush()
        proc.wait(timeout=60)
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
        t.join(timeout=2.0)

    elapsed = round(time.perf_counter() - t0, 2)
    report_path = TMP_SERVER / f"phase0_world_report_{stage}.json"
    if not os.path.isfile(win_long_path(report_path)):
        raise FileNotFoundError(f"Missing selftest report: {report_path}")
    rep = read_json_utf8(report_path)

    # Scan console log for Starfall fatal issues vs harmless 3rd-party client-mixin noise on dedicated server
    bad_lines = [
        ln for ln in lines
        if ("starfall_bastion" in ln and ("MixinApplyError" in ln or "Error loading mod" in ln or "Failed to load mod" in ln))
        or ("com.starfall.bastion" in ln and ("Exception" in ln or "ERROR" in ln))
    ]
    third_party_noise = [
        ln for ln in lines
        if "MixinApplyError" in ln and "starfall_bastion" not in ln
    ]
    return {
        "stage": stage,
        "elapsed_s": elapsed,
        "exit_code": proc.returncode,
        "selftest": rep,
        "bad_log_lines": bad_lines[:20],
        "third_party_mixin_noise_count": len(third_party_noise),
    }


def main() -> int:
    configure_utf8_stdio()
    ensure_dir(ARTIFACTS_DIR)
    runs: list[dict[str, Any]] = []

    try:
        print("[PROBE] Run 1/4: Seed 20260101 (Part 1 — Full Lifecycle, Thin-Crust, Spawns, Recipes, Rollback, Downed/Relic)")
        _provision_server("20260101", wipe_world=True)
        runs.append(_run_server_stage("part1"))

        print("[PROBE] Run 2/4: Seed 20260101 (Part 2 — Cold Restart Persistence on SAME world)")
        _provision_server("20260101", wipe_world=False)
        runs.append(_run_server_stage("part2"))

        print("[PROBE] Run 3/4: Seed 42 (Multi-Seed Worldgen & Site Bounds)")
        _provision_server("42", wipe_world=True)
        runs.append(_run_server_stage("worldgen_only"))

        print("[PROBE] Run 4/4: Seed 99999 (Multi-Seed Worldgen & Site Bounds)")
        _provision_server("99999", wipe_world=True)
        runs.append(_run_server_stage("worldgen_only"))

        all_ok = all(
            r.get("exit_code") == 0
            and isinstance(r.get("selftest"), dict)
            and r["selftest"].get("ok") is True
            and not r.get("bad_log_lines")
            for r in runs
        )
        summary = {"ok": all_ok, "runs": runs}
        out_file = ARTIFACTS_DIR / "phase0_probe_report.json"
        write_json_utf8(out_file, summary)
        print(f"[PROBE_RESULT] ok={all_ok} report={out_file}")
        for r in runs:
            print(f"  - stage={r['stage']} seed={r['selftest'].get('worldSeed')} ok={r['selftest'].get('ok')} elapsed={r['elapsed_s']}s bad_lines={len(r['bad_log_lines'])}")
            for chk in r["selftest"].get("checks", []):
                status = "PASS" if chk.get("ok") else "FAIL"
                detail = chk.get("detail") if chk.get("ok") else chk.get("error")
                print(f"      [{status}] {chk.get('name')}: {detail}")
        return 0 if all_ok else 1
    finally:
        # Leave logs inspectable if needed, but detach junction cleanly or clean temp world
        pass


if __name__ == "__main__":
    raise SystemExit(main())
