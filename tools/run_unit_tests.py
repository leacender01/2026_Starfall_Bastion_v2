"""1-second pure-Java unit test runner (zero NeoForge boot required)."""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
from typing import Sequence

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from utils import (  # noqa: E402
    LEGACY_PACK_ROOT,
    PACK_ROOT,
    configure_utf8_stdio,
    ensure_dir,
    find_jdk21_bin,
    win_long_path,
    write_utf8,
)

PURE_JAVA_SOURCES = [
    "com/starfall/bastion/config/StarfallConfig.java",
    "com/starfall/bastion/core/DownedLogic.java",
    "com/starfall/bastion/core/RulePredicates.java",
    "com/starfall/bastion/core/SitePlanner.java",
    "com/starfall/bastion/state/CampaignPhase.java",
    "com/starfall/bastion/state/CitadelAnchor.java",
    "com/starfall/bastion/state/DawnSnapshot.java",
    "com/starfall/bastion/state/DawnSnapshotRingBuffer.java",
    "com/starfall/bastion/state/DifficultyId.java",
    "com/starfall/bastion/state/LedgerState.java",
    "com/starfall/bastion/state/SiteAnchor.java",
    "com/starfall/bastion/state/TerrainMode.java",
    "com/starfall/bastion/util/TextNormalizer.java",
]


def _find_gson_jar() -> str:
    search_roots = [
        PACK_ROOT / "03_instance" / "server" / "libraries",
        LEGACY_PACK_ROOT / "03_instance" / "server" / "libraries",
        LEGACY_PACK_ROOT / "03_instance" / "client" / "libraries",
    ]
    appdata = os.environ.get("APPDATA", "").strip()
    if appdata:
        search_roots.append(Path(appdata) / "PrismLauncher" / "libraries")
    for root in search_roots:
        gson_dir = root / "com" / "google" / "code" / "gson" / "gson"
        if os.path.isdir(win_long_path(gson_dir)):
            for p in sorted(gson_dir.rglob("gson-*.jar"), reverse=True):
                if "sources" not in p.name.lower():
                    return p.resolve().as_posix()
    raise FileNotFoundError("Could not locate gson jar in local libraries")


def run_unit_tests() -> int:
    t0 = time.perf_counter()
    javac_exe = find_jdk21_bin("javac")
    java_exe = find_jdk21_bin("java")
    gson_jar = _find_gson_jar()

    core_dir = PACK_ROOT / "core_mod"
    main_java = core_dir / "src" / "main" / "java"
    test_java = core_dir / "src" / "test" / "java"
    out_dir = core_dir / "_build_cls" / "unit_tests"
    if os.path.exists(win_long_path(out_dir)):
        shutil.rmtree(win_long_path(out_dir))
    ensure_dir(out_dir)

    srcs: list[str] = []
    for rel in PURE_JAVA_SOURCES:
        p = main_java / rel
        if not os.path.isfile(win_long_path(p)):
            raise FileNotFoundError(f"Missing pure-Java source: {p}")
        srcs.append(p.resolve().as_posix())
    for tp in sorted(test_java.rglob("*.java")):
        srcs.append(tp.resolve().as_posix())

    try:
        argfile = out_dir / "unit_args.txt"
        lines = [
            "--release 21",
            "-proc:none",
            "-encoding UTF-8",
            f'-cp "{gson_jar}"',
            f'-d "{out_dir.resolve().as_posix()}"',
        ] + [f'"{s}"' for s in srcs]
        write_utf8(argfile, "\n".join(lines) + "\n")

        cproc = subprocess.run([javac_exe, f"@{argfile}"], capture_output=True, text=True, encoding="utf-8", errors="replace")
        if cproc.returncode != 0:
            print(cproc.stdout)
            print(cproc.stderr, file=sys.stderr)
            return cproc.returncode

        cp = os.pathsep.join([out_dir.resolve().as_posix(), gson_jar])
        rproc = subprocess.run(
            [java_exe, "-ea", "-cp", cp, "com.starfall.bastion.Phase0UnitTests"],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if rproc.stdout:
            print(rproc.stdout.strip())
        if rproc.stderr:
            print(rproc.stderr.strip(), file=sys.stderr)
        elapsed = time.perf_counter() - t0
        print(f"[TIMING] pure-Java unit suite finished in {elapsed:.2f}s (exit={rproc.returncode})")
        return rproc.returncode
    finally:
        if os.path.exists(win_long_path(out_dir)):
            shutil.rmtree(win_long_path(out_dir), ignore_errors=True)


def main(argv: Sequence[str] | None = None) -> int:
    configure_utf8_stdio()
    _ = argv
    return run_unit_tests()


if __name__ == "__main__":
    raise SystemExit(main())
