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
    "com/starfall/bastion/building/BlueprintManifest.java",
    "com/starfall/bastion/building/BuildingConfig.java",
    "com/starfall/bastion/building/CompoundLayoutPlanner.java",
    "com/starfall/bastion/building/DawnDiffCodec.java",
    "com/starfall/bastion/building/RoadNetworkPlanner.java",
    "com/starfall/bastion/building/StructureRegistry.java",
    "com/starfall/bastion/building/TerrainGrid.java",
    "com/starfall/bastion/building/TerrainSiteScanner.java",
    "com/starfall/bastion/building/WorldLayoutPlanner.java",
    "com/starfall/bastion/companion/CompanionAndMerchantStore.java",
    "com/starfall/bastion/companion/CompanionConfig.java",
    "com/starfall/bastion/companion/CompanionTacticsLogic.java",
    "com/starfall/bastion/companion/MerchantConfig.java",
    "com/starfall/bastion/config/StarfallConfig.java",
    "com/starfall/bastion/construction/ConstructionConfig.java",
    "com/starfall/bastion/construction/ConstructionLedgerLogic.java",
    "com/starfall/bastion/construction/FieldConstructionStore.java",
    "com/starfall/bastion/construction/FrontlineCorridorLogic.java",
    "com/starfall/bastion/construction/SapperProtectionRules.java",
    "com/starfall/bastion/construction/TrenchGeometryLogic.java",
    "com/starfall/bastion/core/DownedLogic.java",
    "com/starfall/bastion/core/RulePredicates.java",
    "com/starfall/bastion/core/SitePlanner.java",
    "com/starfall/bastion/defense/DefenseConfig.java",
    "com/starfall/bastion/defense/DefenseStore.java",
    "com/starfall/bastion/defense/DefenseTargetingLogic.java",
    "com/starfall/bastion/defense/PowerGridLogic.java",
    "com/starfall/bastion/logistics/ConvoyKinematicsLogic.java",
    "com/starfall/bastion/logistics/ConvoyManeuverPlanner.java",
    "com/starfall/bastion/logistics/ConvoyRoadGraph.java",
    "com/starfall/bastion/logistics/ConvoySplinePath.java",
    "com/starfall/bastion/logistics/FleetPolicyLogic.java",
    "com/starfall/bastion/logistics/HqAStarPlanner.java",
    "com/starfall/bastion/logistics/LogisticsConfig.java",
    "com/starfall/bastion/logistics/LogisticsStore.java",
    "com/starfall/bastion/logistics/OutpostLogisticsLogic.java",
    "com/starfall/bastion/state/CampaignPhase.java",
    "com/starfall/bastion/state/CitadelAnchor.java",
    "com/starfall/bastion/state/DawnSnapshot.java",
    "com/starfall/bastion/state/DawnSnapshotRingBuffer.java",
    "com/starfall/bastion/state/DifficultyId.java",
    "com/starfall/bastion/state/LedgerState.java",
    "com/starfall/bastion/state/SiteAnchor.java",
    "com/starfall/bastion/state/TerrainMode.java",
    "com/starfall/bastion/util/TextNormalizer.java",
    "com/starfall/bastion/warfront/WarfrontConfig.java",
    "com/starfall/bastion/warfront/WarfrontDirectorLogic.java",
    "com/starfall/bastion/warfront/WarfrontStore.java",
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


def run_unit_tests(dump_overview_path: str | None = None) -> int:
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
        rc = 0
        if dump_overview_path:
            rproc = subprocess.run(
                [java_exe, "-ea", "-cp", cp, "com.starfall.bastion.Phase1UnitTests", "--dump-overview", dump_overview_path],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            if rproc.stdout:
                print(rproc.stdout.strip())
            if rproc.stderr:
                print(rproc.stderr.strip(), file=sys.stderr)
            return rproc.returncode
        for main_cls in (
            "com.starfall.bastion.Phase0UnitTests",
            "com.starfall.bastion.Phase1UnitTests",
            "com.starfall.bastion.Phase2UnitTests",
            "com.starfall.bastion.Phase3UnitTests",
            "com.starfall.bastion.Phase4UnitTests",
            "com.starfall.bastion.Phase5UnitTests",
            "com.starfall.bastion.Phase6UnitTests",
        ):
            rproc = subprocess.run(
                [java_exe, "-ea", "-cp", cp, main_cls],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            if rproc.stdout:
                print(rproc.stdout.strip())
            if rproc.stderr:
                print(rproc.stderr.strip(), file=sys.stderr)
            if rproc.returncode != 0:
                rc = rproc.returncode
                break
        elapsed = time.perf_counter() - t0
        print(f"[TIMING] pure-Java unit suite finished in {elapsed:.2f}s (exit={rc})")
        return rc
    finally:
        if os.path.exists(win_long_path(out_dir)):
            shutil.rmtree(win_long_path(out_dir), ignore_errors=True)


def main(argv: Sequence[str] | None = None) -> int:
    import argparse
    configure_utf8_stdio()
    parser = argparse.ArgumentParser(description="Run Starfall Phase 0/1 pure-Java unit tests.")
    parser.add_argument("--dump-overview", default=None, help="Dump layout/road overview JSON to this path instead of tests.")
    args = parser.parse_args(argv)
    return run_unit_tests(dump_overview_path=args.dump_overview)


if __name__ == "__main__":
    raise SystemExit(main())
