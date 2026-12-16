"""2-second JDK 21 javac builder, AST/control-char gate, and automatic SYMBOL_MAP.md generator."""

from __future__ import annotations

import argparse
import ast
import builtins
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from typing import Any, Sequence
import zipfile

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from utils import (  # noqa: E402
    FACTORY_ROOT,
    LEGACY_PACK_ROOT,
    PACK_ROOT,
    compute_sha1,
    compute_sha512,
    configure_utf8_stdio,
    copy_file_long,
    ensure_dir,
    find_jdk21_bin,
    get_tool_cache_dir,
    read_json_utf8,
    read_utf8,
    win_long_path,
    write_json_utf8,
    write_utf8,
)

JAR_NAME = "starfall_bastion-0.1.0.jar"
FIXED_ZIP_TIME = (2026, 1, 1, 0, 0, 0)


def collect_classpath_jars() -> list[str]:
    """Collect MC 1.21.1, NeoForge 21.1.268, LWJGL, and 3rd-party mod JARs (read-only from local caches)."""
    raw_jars: list[Path] = []
    search_lib_roots = [
        PACK_ROOT / "03_instance" / "server" / "libraries",
        PACK_ROOT / "03_instance" / "client" / "libraries",
        LEGACY_PACK_ROOT / "03_instance" / "server" / "libraries",
        LEGACY_PACK_ROOT / "03_instance" / "client" / "libraries",
    ]
    for lroot in search_lib_roots:
        if not os.path.isdir(win_long_path(lroot)):
            continue
        for p in sorted(lroot.rglob("*.jar")):
            nl = p.name.lower()
            if "natives" in nl or nl.endswith("-slim.jar") or nl == "minecraft-1.21.1-client.jar":
                continue
            raw_jars.append(p)

    prism_env = os.environ.get("PRISM_LIBRARIES", "").strip()
    appdata = os.environ.get("APPDATA", "").strip()
    prism_libs = Path(prism_env) if prism_env else (Path(appdata) / "PrismLauncher" / "libraries" if appdata else None)
    if prism_libs is not None and os.path.isdir(win_long_path(prism_libs)):
        mc_client_dir = prism_libs / "net" / "minecraft" / "client"
        if os.path.isdir(win_long_path(mc_client_dir)):
            for p in sorted(mc_client_dir.rglob("*.jar")):
                nl = p.name.lower()
                if nl.endswith("-srg.jar") or nl.endswith("-extra.jar"):
                    raw_jars.append(p)
        nf_dir = prism_libs / "net" / "neoforged" / "neoforge" / "21.1.268"
        if os.path.isdir(win_long_path(nf_dir)):
            for p in sorted(nf_dir.glob("*.jar")):
                raw_jars.append(p)
        allow_tokens = (
            "lwjgl-glfw", "lwjgl/3.3", "joml", "datafixerupper", "authlib", "brigadier",
            "guava", "gson", "slf4j", "fastutil", "commons", "annotations",
            "fancymodloader", "/bus/", "mergetool",
        )
        for p in sorted(prism_libs.rglob("*.jar")):
            posix_low = p.as_posix().lower()
            nl = p.name.lower()
            if "natives" in nl or nl.endswith("-slim.jar") or nl == "minecraft-1.21.1-client.jar":
                continue
            if any(tok in posix_low for tok in allow_tokens):
                raw_jars.append(p)

    # Strictly use v2 mod_list filenames so removed mods (kubejs/rhino/lootjs/playerrevive) NEVER sneak onto classpath
    ml = read_json_utf8(PACK_ROOT / "01_blueprint" / "mod_list.json")
    allowed_3p_jars = {
        str(m.get("filename") or "")
        for m in ml.get("mods", [])
        if isinstance(m, dict) and str(m.get("source") or "") != "local"
    }
    mod_dirs = [
        PACK_ROOT / "03_instance" / "server" / "mods",
        PACK_ROOT / "03_instance" / "client" / "mods",
        LEGACY_PACK_ROOT / "03_instance" / "server" / "mods",
        LEGACY_PACK_ROOT / "03_instance" / "client" / "mods",
        FACTORY_ROOT / "_engine" / "_mod_cache",
    ]
    for mdir in mod_dirs:
        if os.path.isdir(win_long_path(mdir)):
            for p in sorted(mdir.glob("*.jar")):
                if p.name in allowed_3p_jars:
                    raw_jars.append(p)

    seen: set[str] = set()
    uniq: list[str] = []
    # Prioritize NeoForge patched MC jars (client/server/universal) ahead of raw vanilla srg/extra jars
    def _sort_key(p: Path) -> tuple[int, str]:
        nl = p.name.lower()
        if nl.startswith("neoforge-21.1.268-universal"):
            return (0, nl)
        if nl.startswith("neoforge-21.1.268-client"):
            return (1, nl)
        if nl.startswith("neoforge-21.1.268-server"):
            return (2, nl)
        if nl.endswith("-srg.jar") or nl.endswith("-extra.jar"):
            return (9, nl)
        return (5, p.as_posix().lower())

    for p in sorted(raw_jars, key=_sort_key):
        if not os.path.isfile(win_long_path(p)):
            continue
        if p.name.lower().endswith("-installer.jar"):
            continue
        posix = p.resolve().as_posix()
        if posix not in seen:
            seen.add(posix)
            uniq.append(posix)
    return uniq


def scan_python_ast_and_control_chars() -> list[str]:
    """Static gate: check all tools/*.py for control chars < 32 and obvious undefined global names."""
    issues: list[str] = []
    builtin_names = set(dir(builtins)) | {"__file__", "__name__", "__doc__", "__package__"}
    for py_path in sorted(TOOLS_DIR.glob("*.py")):
        raw = read_utf8(py_path)
        for i, ch in enumerate(raw):
            oc = ord(ch)
            if oc < 32 and ch not in ("\n", "\r", "\t"):
                issues.append(f"{py_path.name}: control char 0x{oc:02x} at offset {i}")
                break
        try:
            tree = ast.parse(raw, filename=str(py_path))
        except SyntaxError as exc:
            issues.append(f"{py_path.name}: SyntaxError line {exc.lineno}: {exc.msg}")
            continue
        defined: set[str] = set(builtin_names)
        for node in ast.walk(tree):
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
                defined.add(node.name)
                for arg in getattr(node, "args", ast.arguments()).posonlyargs + getattr(node, "args", ast.arguments()).args + getattr(node, "args", ast.arguments()).kwonlyargs:
                    defined.add(arg.arg)
                if getattr(node, "args", None) and node.args.vararg:
                    defined.add(node.args.vararg.arg)
                if getattr(node, "args", None) and node.args.kwarg:
                    defined.add(node.args.kwarg.arg)
            elif isinstance(node, ast.Import):
                for alias in node.names:
                    defined.add(alias.asname or alias.name.split(".", 1)[0])
            elif isinstance(node, ast.ImportFrom):
                for alias in node.names:
                    defined.add(alias.asname or alias.name)
            elif isinstance(node, ast.Name) and isinstance(node.ctx, (ast.Store, ast.Del)):
                defined.add(node.id)
            elif isinstance(node, ast.ExceptHandler) and node.name:
                defined.add(node.name)
            elif isinstance(node, ast.alias):
                defined.add(node.asname or node.name.split(".", 1)[0])
            elif isinstance(node, ast.Global):
                defined.update(node.names)
        # Check module-level & function Load names (excluding comprehension targets collected below)
        comp_targets: set[str] = set()
        for node in ast.walk(tree):
            if isinstance(node, ast.comprehension):
                for t in ast.walk(node.target):
                    if isinstance(t, ast.Name):
                        comp_targets.add(t.id)
            elif isinstance(node, ast.Lambda):
                for arg in node.args.posonlyargs + node.args.args + node.args.kwonlyargs:
                    comp_targets.add(arg.arg)
        known = defined | comp_targets
        for node in ast.walk(tree):
            if isinstance(node, ast.Name) and isinstance(node.ctx, ast.Load):
                if node.id not in known:
                    issues.append(f"{py_path.name}:{node.lineno}: potentially undefined name '{node.id}'")
    return issues


def regenerate_symbol_map() -> Path:
    """Auto-extract live Java symbols, registered IDs, commands, config keys, and tools into SYMBOL_MAP.md."""
    java_dir = PACK_ROOT / "core_mod" / "src" / "main" / "java"
    java_files = sorted(java_dir.rglob("*.java"))
    classes_info: list[str] = []
    registered_items: list[str] = []
    registered_blocks: list[str] = []
    commands_list: list[str] = []

    for jf in java_files:
        rel = jf.relative_to(java_dir).as_posix()
        txt = read_utf8(jf)
        pkg_m = re.search(r"^\s*package\s+([\w.]+);", txt, re.M)
        pkg = pkg_m.group(1) if pkg_m else ""
        cls_m = re.search(r"\bpublic\s+(?:final\s+|abstract\s+)?(?:class|interface|enum|record)\s+(\w+)", txt)
        cls_name = cls_m.group(1) if cls_m else jf.stem
        pub_methods = re.findall(
            r"^\s*public\s+(?:static\s+)?(?:synchronized\s+)?(?:<[^>]+>\s+)?[\w.<>\[\]?,\s]+\s+(\w+)\s*\(",
            txt,
            re.M,
        )
        uniq_methods = []
        for m in pub_methods:
            if m != cls_name and m not in uniq_methods:
                uniq_methods.append(m)
        classes_info.append(f"- `{pkg}.{cls_name}` ([{jf.name}](file:///{jf.as_posix()})): {', '.join(f'`{m}`' for m in uniq_methods[:12])}")

        if jf.name == "StarfallRegistry.java":
            for m in re.findall(r'ITEMS\.register\(\s*"([a-z0-9_]+)"', txt):
                tok = f"`starfall_bastion:{m}`"
                if tok not in registered_items:
                    registered_items.append(tok)
            for m in re.findall(r'BLOCKS\.register\(\s*"([a-z0-9_]+)"', txt):
                tok = f"`starfall_bastion:{m}`"
                if tok not in registered_blocks:
                    registered_blocks.append(tok)
            for m in re.findall(r'registerCrateBlock\(\s*"([a-z0-9_]+)"', txt):
                tok = f"`starfall_bastion:{m}`"
                if tok not in registered_blocks:
                    registered_blocks.append(tok)
                if tok not in registered_items:
                    registered_items.append(tok)
        if jf.name == "StarfallCommands.java":
            for m in re.findall(r'Commands\.literal\(\s*"([a-z0-9_]+)"', txt):
                if m not in commands_list:
                    commands_list.append(m)

    cfg_dir = PACK_ROOT / "01_blueprint" / "manual_overrides" / "config" / "starfall"
    cfg_lines: list[str] = []
    for cf in sorted(cfg_dir.glob("*.json")):
        data = read_json_utf8(cf)
        keys = sorted(data.keys()) if isinstance(data, dict) else []
        cfg_lines.append(f"- `config/starfall/{cf.name}`: {', '.join(f'`{k}`' for k in keys)}")

    tool_lines: list[str] = []
    for pf in sorted(TOOLS_DIR.glob("*.py")):
        raw = read_utf8(pf)
        try:
            tree = ast.parse(raw)
            fns = [n.name for n in tree.body if isinstance(n, ast.FunctionDef) and not n.name.startswith("_")]
        except SyntaxError:
            fns = []
        tool_lines.append(f"- `tools/{pf.name}`: {', '.join(f'`{fn}`' for fn in fns[:10])}")

    md = [
        "# Starfall Bastion v2 — Auto-Generated SYMBOL_MAP",
        "",
        "*(Auto-generated from disk source by `tools/build_core_mod.py`; never hand-edit.)*",
        "",
        "## 1. Registered `starfall_bastion` Blocks & Items",
        f"- **Blocks ({len(registered_blocks)})**: {', '.join(registered_blocks)}",
        f"- **Items ({len(registered_items)})**: {', '.join(registered_items)}",
        "",
        "## 2. Brigadier Commands (`/starfall`)",
        f"- Literals: {', '.join(f'`{c}`' for c in commands_list)}",
        "",
        "## 3. External Config Schemas (`config/starfall/*.json`)",
        *cfg_lines,
        "",
        f"## 4. Core Mod Java Classes ({len(java_files)} files)",
        *classes_info,
        "",
        "## 5. Build, Test & Release Tools (`tools/*.py`)",
        *tool_lines,
        "",
    ]
    out_path = PACK_ROOT / "SYMBOL_MAP.md"
    write_utf8(out_path, "\n".join(md))
    return out_path


def _write_deterministic_jar(cls_dir: Path, res_dir: Path, dist_jar: Path) -> None:
    ensure_dir(dist_jar.parent)
    tmp_jar = dist_jar.with_suffix(".jar.tmp")
    entries: list[tuple[str, Path]] = []

    if os.path.isdir(win_long_path(res_dir)):
        for rpath in sorted(res_dir.rglob("*")):
            if os.path.isfile(win_long_path(rpath)):
                arc = rpath.relative_to(res_dir).as_posix()
                entries.append((arc, rpath))

    for cpath in sorted(cls_dir.rglob("*.class")):
        arc = cpath.relative_to(cls_dir).as_posix()
        entries.append((arc, cpath))

    entries.sort(key=lambda item: item[0])
    with zipfile.ZipFile(win_long_path(tmp_jar), "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for arc, src in entries:
            zinfo = zipfile.ZipInfo(arc, date_time=FIXED_ZIP_TIME)
            zinfo.compress_type = zipfile.ZIP_DEFLATED
            with open(win_long_path(src), "rb") as fh:
                zf.writestr(zinfo, fh.read())

    with zipfile.ZipFile(win_long_path(tmp_jar), "r") as zf:
        bad = zf.testzip()
        if bad is not None:
            raise RuntimeError(f"Corrupt jar entry: {bad}")

    os.replace(win_long_path(tmp_jar), win_long_path(dist_jar))


def build_core_mod(*, sync_instances: bool = True, update_mod_list: bool = True, force: bool = False) -> dict[str, Any]:
    ast_issues = scan_python_ast_and_control_chars()
    if ast_issues:
        raise RuntimeError("Static Python AST/control-char gate failed:\n  " + "\n  ".join(ast_issues))

    core_dir = PACK_ROOT / "core_mod"
    src_dir = core_dir / "src" / "main" / "java"
    res_dir = core_dir / "src" / "main" / "resources"
    dist_jar = core_dir / "dist" / JAR_NAME
    java_srcs = sorted(src_dir.rglob("*.java"))
    if not java_srcs:
        raise FileNotFoundError(f"No .java files found under {src_dir}")

    cache_path = get_tool_cache_dir(PACK_ROOT) / "core_build_cache.json"
    fp_h = hashlib.sha256()
    for p in java_srcs + sorted(res_dir.rglob("*")):
        if os.path.isfile(win_long_path(p)):
            fp_h.update(f"{p.relative_to(core_dir).as_posix()}:{compute_sha1(p)}\n".encode("utf-8"))
    input_fp = fp_h.hexdigest()

    if not force and os.path.isfile(win_long_path(dist_jar)) and os.path.isfile(win_long_path(cache_path)):
        try:
            cached = read_json_utf8(cache_path)
            if isinstance(cached, dict) and cached.get("input_fingerprint") == input_fp and cached.get("jar_sha1") == compute_sha1(dist_jar):
                sym_path = regenerate_symbol_map()
                return {
                    "ok": True,
                    "cached": True,
                    "java_files": len(java_srcs),
                    "class_files": int(cached.get("class_files") or 0),
                    "jar_path": str(dist_jar),
                    "size_bytes": os.path.getsize(win_long_path(dist_jar)),
                    "sha1": cached["jar_sha1"],
                    "symbol_map": str(sym_path),
                    "synced": [],
                }
        except Exception:
            pass

    javac_exe = find_jdk21_bin("javac")
    jars = collect_classpath_jars()
    if not jars:
        raise RuntimeError("No classpath jars found for compiling starfall_bastion.")

    cls_dir = core_dir / "_build_cls"
    if os.path.exists(win_long_path(cls_dir)):
        shutil.rmtree(win_long_path(cls_dir))
    ensure_dir(cls_dir)

    try:
        argfile = cls_dir / "args.txt"
        lines = [
            "--release 21",
            "-proc:none",
            "-encoding UTF-8",
            '-cp "' + os.pathsep.join(jars) + '"',
            '-d "' + cls_dir.resolve().as_posix() + '"',
        ]
        for js in java_srcs:
            lines.append('"' + js.resolve().as_posix() + '"')
        write_utf8(argfile, "\n".join(lines) + "\n")

        proc = subprocess.run(
            [javac_exe, f"@{argfile}"],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if proc.stdout:
            print(proc.stdout.strip())
        if proc.stderr:
            print(proc.stderr.strip(), file=sys.stderr)
        if proc.returncode != 0:
            raise RuntimeError(f"javac failed with exit code {proc.returncode}")

        class_count = len(list(cls_dir.rglob("*.class")))
        _write_deterministic_jar(cls_dir, res_dir, dist_jar)
    finally:
        if os.path.exists(win_long_path(cls_dir)):
            shutil.rmtree(win_long_path(cls_dir), ignore_errors=True)

    sha1 = compute_sha1(dist_jar)
    sha512 = compute_sha512(dist_jar)
    size_bytes = os.path.getsize(win_long_path(dist_jar))

    if update_mod_list:
        ml_path = PACK_ROOT / "01_blueprint" / "mod_list.json"
        ml = read_json_utf8(ml_path)
        for m in ml.get("mods", []):
            if isinstance(m, dict) and (m.get("slug") == "starfall-bastion" or m.get("filename") == JAR_NAME):
                m["sha1"] = sha1
                m["sha512"] = sha512
        write_json_utf8(ml_path, ml)

    synced: list[str] = []
    if sync_instances:
        for side in ("server", "client"):
            mods_dir = PACK_ROOT / "03_instance" / side / "mods"
            if os.path.isdir(win_long_path(mods_dir)):
                dst = mods_dir / JAR_NAME
                copy_file_long(dist_jar, dst)
                synced.append(str(dst))

    sym_path = regenerate_symbol_map()
    try:
        write_json_utf8(cache_path, {"input_fingerprint": input_fp, "jar_sha1": sha1, "class_files": class_count})
    except Exception:
        pass

    return {
        "ok": True,
        "cached": False,
        "java_files": len(java_srcs),
        "class_files": class_count,
        "jar_path": str(dist_jar),
        "size_bytes": size_bytes,
        "sha1": sha1,
        "symbol_map": str(sym_path),
        "synced": synced,
    }


def main(argv: Sequence[str] | None = None) -> int:
    configure_utf8_stdio()
    parser = argparse.ArgumentParser(description="Build starfall_bastion pure-Java core mod.")
    parser.add_argument("--no-sync", action="store_true", help="Skip copying JAR to 03_instance/{server,client}/mods.")
    parser.add_argument("--no-modlist", action="store_true", help="Skip updating 01_blueprint/mod_list.json.")
    parser.add_argument("--force", action="store_true", help="Rebuild unconditionally.")
    args = parser.parse_args(argv)
    res = build_core_mod(sync_instances=not args.no_sync, update_mod_list=not args.no_modlist, force=args.force)
    print(f"[OK] build_core_mod: {json.dumps(res, ensure_ascii=False)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
