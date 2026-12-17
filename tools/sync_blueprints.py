"""One-way read-only importer for pure .nbt blueprints + clean v2 manifest/json/buildings.json generator."""

from __future__ import annotations

import argparse
import gzip
import json
import os
from pathlib import Path
import re
import struct
import sys
from typing import Any, Sequence

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from utils import (  # noqa: E402
    LEGACY_PACK_ROOT,
    PACK_ROOT,
    configure_utf8_stdio,
    copy_file_long,
    ensure_dir,
    read_utf8,
    win_long_path,
    write_json_utf8,
)

EXCLUDED_NBT_PREFIXES = (
    "base/master_ground_deck",
    "base/wall_north",
    "base/wall_south",
    "base/wall_east",
    "base/wall_west",
)

CORE_SLOTS_ORDER = [
    "command_hub",
    "arms_logistics",
    "reactor_plant",
    "ae2_logistics_center",
    "airpad_radar",
    "field_hospital",
    "barracks_quarters",
]


def _read_nbt_tag(fh: Any, tag_type: int) -> Any:
    if tag_type == 1:
        return struct.unpack(">b", fh.read(1))[0]
    if tag_type == 2:
        return struct.unpack(">h", fh.read(2))[0]
    if tag_type == 3:
        return struct.unpack(">i", fh.read(4))[0]
    if tag_type == 4:
        return struct.unpack(">q", fh.read(8))[0]
    if tag_type == 5:
        return struct.unpack(">f", fh.read(4))[0]
    if tag_type == 6:
        return struct.unpack(">d", fh.read(8))[0]
    if tag_type == 7:
        n = struct.unpack(">i", fh.read(4))[0]
        return fh.read(n)
    if tag_type == 8:
        n = struct.unpack(">H", fh.read(2))[0]
        return fh.read(n).decode("utf-8", "replace")
    if tag_type == 9:
        elem_type = struct.unpack(">b", fh.read(1))[0]
        n = struct.unpack(">i", fh.read(4))[0]
        return [_read_nbt_tag(fh, elem_type) for _ in range(n)]
    if tag_type == 10:
        out: dict[str, Any] = {}
        while True:
            ct = struct.unpack(">b", fh.read(1))[0]
            if ct == 0:
                break
            name = _read_nbt_tag(fh, 8)
            out[name] = _read_nbt_tag(fh, ct)
        return out
    if tag_type == 11:
        n = struct.unpack(">i", fh.read(4))[0]
        return [struct.unpack(">i", fh.read(4))[0] for _ in range(n)]
    if tag_type == 12:
        n = struct.unpack(">i", fh.read(4))[0]
        return [struct.unpack(">q", fh.read(8))[0] for _ in range(n)]
    raise ValueError(f"Unsupported NBT tag type: {tag_type}")


def _read_nbt_size(path: Path) -> list[int]:
    with open(win_long_path(path), "rb") as raw:
        with gzip.GzipFile(fileobj=raw, mode="rb") as gz:
            root_type = struct.unpack(">b", gz.read(1))[0]
            if root_type != 10:
                return [16, 12, 16]
            _ = _read_nbt_tag(gz, 8)
            compound = _read_nbt_tag(gz, 10)
            sz = compound.get("size")
            if isinstance(sz, list) and len(sz) == 3:
                return [int(sz[0]), int(sz[1]), int(sz[2])]
    return [16, 12, 16]


def _extract_legacy_manifests() -> tuple[dict[str, Any], dict[str, Any]]:
    manifest_js = (
        LEGACY_PACK_ROOT
        / "01_blueprint"
        / "manual_overrides"
        / "kubejs"
        / "server_scripts"
        / "starfall_mod_architect_manifest.js"
    )
    if not os.path.isfile(win_long_path(manifest_js)):
        raise FileNotFoundError(f"Legacy manifest metadata source not found: {manifest_js}")
    txt = read_utf8(manifest_js)
    m_arch = re.search(r"var _SB_ARCH_MANIFEST\s*=\s*(\{.*?\});", txt, re.S)
    m_slot = re.search(r"var _SB_SLOT_MANIFEST\s*=\s*(\{.*?\});", txt, re.S)
    if not m_arch or not m_slot:
        raise RuntimeError("Failed parsing _SB_ARCH_MANIFEST / _SB_SLOT_MANIFEST from legacy reference.")
    return json.loads(m_arch.group(1)), json.loads(m_slot.group(1))


def _default_json_blueprints() -> dict[str, dict[str, Any]]:
    sea_pier_dock = {
        "id": "json/sea_pier_dock",
        "format": "json",
        "category": "parts",
        "size": [15, 7, 15],
        "groundY": 1,
        "palette": {
            "S": "create:industrial_iron_block",
            "D": "factory_blocks:large_plating",
            "F": "mcwfences:panelled_metal_fence",
            "L": "chipped:hazard_orange_concrete",
            "G": "minecraft:light[level=13]",
        },
        "boxes": [
            {"min": [0, 0, 0], "max": [0, 1, 0], "block": "S"},
            {"min": [14, 0, 0], "max": [14, 1, 0], "block": "S"},
            {"min": [0, 0, 14], "max": [0, 1, 14], "block": "S"},
            {"min": [14, 0, 14], "max": [14, 1, 14], "block": "S"},
            {"min": [0, 1, 0], "max": [14, 1, 14], "block": "D"},
            {"min": [0, 1, 0], "max": [14, 1, 0], "block": "L"},
            {"min": [0, 1, 14], "max": [14, 1, 14], "block": "L"},
            {"min": [0, 2, 0], "max": [0, 2, 14], "block": "F"},
            {"min": [14, 2, 0], "max": [14, 2, 14], "block": "F"},
            {"min": [3, 4, 3], "max": [3, 4, 3], "block": "G"},
            {"min": [11, 4, 11], "max": [11, 4, 11], "block": "G"},
        ],
        "sockets": [
            {"name": "harbor_north", "face": "north", "pos": [7, 1, 0], "size": [7, 4], "socketType": "road"},
            {"name": "harbor_south", "face": "south", "pos": [7, 1, 14], "size": [7, 4], "socketType": "road"},
        ],
    }

    road_checkpoint = {
        "id": "json/road_checkpoint_barricade",
        "format": "json",
        "category": "roadforts",
        "size": [11, 5, 7],
        "groundY": 0,
        "palette": {
            "B": "ae2:sky_stone_brick",
            "I": "create:industrial_iron_block",
            "H": "fcp:hesco_sand",
            "W": "superbwarfare:barbed_wire",
            "L": "minecraft:light[level=12]",
        },
        "boxes": [
            {"min": [0, 0, 0], "max": [10, 0, 6], "block": "B"},
            {"min": [0, 1, 0], "max": [1, 3, 6], "block": "I"},
            {"min": [9, 1, 0], "max": [10, 3, 6], "block": "I"},
            {"min": [0, 4, 0], "max": [10, 4, 6], "block": "I"},
            {"min": [2, 1, 0], "max": [3, 1, 0], "block": "H"},
            {"min": [7, 1, 0], "max": [8, 1, 0], "block": "H"},
            {"min": [2, 1, 6], "max": [3, 1, 6], "block": "H"},
            {"min": [7, 1, 6], "max": [8, 1, 6], "block": "H"},
            {"min": [0, 5, 0], "max": [1, 5, 0], "block": "W"},
            {"min": [9, 5, 6], "max": [10, 5, 6], "block": "W"},
            {"min": [5, 3, 3], "max": [5, 3, 3], "block": "L"},
        ],
        "sockets": [
            {"name": "road_north", "face": "north", "pos": [5, 0, 0], "size": [5, 4], "socketType": "road"},
            {"name": "road_south", "face": "south", "pos": [5, 0, 6], "size": [5, 4], "socketType": "road"},
        ],
    }

    return {
        "sea_pier_dock": sea_pier_dock,
        "road_checkpoint_barricade": road_checkpoint,
    }


def _default_buildings_json() -> dict[str, Any]:
    return {
        "minWritableY": 49,
        "minCutY": 50,
        "seaDeckY": 67,
        "seaPillarSpacing": 12,
        "maxMillisPerTick": 1.8,
        "maxBlocksPerTick": 600,
        "hqScatter": {
            "coreRadiusMin": 26,
            "coreRadiusMax": 68,
            "outerRadiusMin": 74,
            "outerRadiusMax": 112,
            "slotMargin": 8,
            "maxPlainsSlotDeltaY": 3,
            "maxMountainSlotDeltaY": 6,
            "plainsMaxRelief": 10,
            "seaMinWaterRatio": 0.65,
        },
        "perimeterWall": {
            "wallClearance": 14,
            "minNodeSpacing": 38,
            "maxNodeSpacing": 72,
            "minInteriorAngleDeg": 110.0,
            "minCurveRadius": 24.0,
            "gateTangentWidth": 27,
            "gateOpeningWidth": 9,
            "gateOpeningHeight": 6,
            "wallThickness": 5,
            "wallHeightT1": 7,
            "wallHeightT2": 11,
            "fillDepressionThreshold": 2,
        },
        "roads": {
            "internalMainWidth": 5,
            "internalSpurWidth": 3,
            "spurSkipDistance": 4,
            "externalT1Width": 7,
            "externalT2Width": 5,
            "initialOutboundMeters": 150,
            "bridgeClearanceAboveWater": 3,
            "streamRadiusChunks": 10,
        },
        "worldStructures": {
            "friendlyOutpostCount": 2,
            "enemyOutpostCount": 2,
            "poiCount": 4,
        },
    }


def sync_blueprints() -> dict[str, Any]:
    src_nbt_root = (
        LEGACY_PACK_ROOT
        / "01_blueprint"
        / "manual_overrides"
        / "kubejs"
        / "data"
        / "starfall_architect"
        / "structure"
    )
    if not os.path.isdir(win_long_path(src_nbt_root)):
        raise FileNotFoundError(f"Legacy structure directory not found: {src_nbt_root}")

    cfg_starfall = PACK_ROOT / "01_blueprint" / "manual_overrides" / "config" / "starfall"
    bp_root = cfg_starfall / "blueprints"
    dst_nbt_root = bp_root / "nbt"
    dst_json_root = bp_root / "json"

    ensure_dir(dst_nbt_root)
    ensure_dir(dst_json_root)

    copied_rel_paths: set[str] = set()
    for p in sorted(src_nbt_root.rglob("*.nbt")):
        rel = p.relative_to(src_nbt_root).as_posix()
        if any(rel.startswith(prefix) for prefix in EXCLUDED_NBT_PREFIXES):
            continue
        copy_file_long(p, dst_nbt_root / rel)
        copied_rel_paths.add(rel)

    legacy_arch, legacy_slot = _extract_legacy_manifests()

    templates: dict[str, Any] = {}
    for tpl_id in sorted(legacy_arch.keys()):
        if any(tpl_id.startswith(prefix) for prefix in EXCLUDED_NBT_PREFIXES):
            continue
        entry = legacy_arch[tpl_id]
        raw_tiles = entry.get("tiles") or []
        tiles: list[dict[str, Any]] = []
        for t in raw_tiles:
            tname = str(t.get("template") or "")
            if ":" in tname:
                tname = tname.split(":", 1)[1]
            rel_nbt = f"{tname}.nbt"
            if rel_nbt not in copied_rel_paths:
                raise FileNotFoundError(f"Manifest references missing NBT tile: {rel_nbt}")
            off = t.get("offset") or [0, 0, 0]
            tiles.append({
                "file": f"nbt/{rel_nbt}",
                "offset": [int(off[0]), int(off[1]), int(off[2])],
                "size": _read_nbt_size(dst_nbt_root / rel_nbt),
            })
        sockets_out: list[dict[str, Any]] = []
        for sk in entry.get("sockets") or []:
            pos = sk.get("pos") or [0, 0, 0]
            ssz = sk.get("size") or [3, 3]
            sockets_out.append({
                "name": str(sk.get("name") or "socket"),
                "face": str(sk.get("face") or "south"),
                "pos": [int(pos[0]), int(pos[1]), int(pos[2])],
                "size": [int(ssz[0]), int(ssz[1])],
                "socketType": str(sk.get("socket_type") or "road"),
            })
        sz = entry.get("size") or [16, 12, 16]
        v2_ground_y_overrides = {
            "archetypes/open_pit_gantry_mine": 6,
            "archetypes/subterranean_radar_lab_poi": 11,
        }
        ground_y = int(v2_ground_y_overrides.get(tpl_id, entry.get("ground_y") or 0))
        templates[tpl_id] = {
            "id": tpl_id,
            "format": "nbt",
            "category": tpl_id.split("/", 1)[0],
            "size": [int(sz[0]), int(sz[1]), int(sz[2])],
            "groundY": ground_y,
            "slotId": str(entry.get("slot_id") or ""),
            "tier": int(entry.get("tier") or 0),
            "tiles": tiles,
            "sockets": sockets_out,
        }

    json_bps = _default_json_blueprints()
    for name, bp in sorted(json_bps.items()):
        rel_json = f"json/{name}.json"
        write_json_utf8(dst_json_root / f"{name}.json", bp)
        templates[bp["id"]] = {
            "id": bp["id"],
            "format": "json",
            "category": bp["category"],
            "size": bp["size"],
            "groundY": bp["groundY"],
            "slotId": "",
            "tier": 1,
            "tiles": [{"file": rel_json, "offset": [0, 0, 0], "size": bp["size"]}],
            "sockets": bp.get("sockets") or [],
        }

    inner_slots_out: dict[str, Any] = {}
    legacy_inner = legacy_slot.get("inner_slots") or {}
    for slot_id in CORE_SLOTS_ORDER:
        info = legacy_inner.get(slot_id) or {}
        tiers_map: dict[str, str] = {}
        max_sx = 16
        max_sz = 16
        for t in range(6):
            tk = f"base/{slot_id}_t{t}"
            if tk in templates:
                tiers_map[str(t)] = tk
                tsz = templates[tk]["size"]
                max_sx = max(max_sx, int(tsz[0]))
                max_sz = max(max_sz, int(tsz[2]))
        inner_slots_out[slot_id] = {
            "slotId": slot_id,
            "label": str(info.get("name") or slot_id),
            "startTier": 0,
            "maxTier": 5,
            "maxFootprintXZ": [max_sx, max_sz],
            "roadFace": str(info.get("road_face") or "south"),
            "templatesByTier": tiers_map,
        }

    outer_slots_out: dict[str, Any] = {}
    legacy_outer = legacy_slot.get("outer_slots") or {}
    for slot_id in sorted(legacy_outer.keys()):
        info = legacy_outer[slot_id]
        raw_tiers = info.get("by_tier") or {}
        tiers_map_o: dict[str, str] = {}
        max_sx_o = 23
        max_sz_o = 23
        for tk_str, tpl_ref in raw_tiers.items():
            tpl_s = str(tpl_ref)
            tiers_map_o[str(tk_str)] = tpl_s
            if tpl_s in templates:
                tsz = templates[tpl_s]["size"]
                max_sx_o = max(max_sx_o, int(tsz[0]))
                max_sz_o = max(max_sz_o, int(tsz[2]))
        outer_slots_out[slot_id] = {
            "slotId": slot_id,
            "label": slot_id,
            "startTier": 1,
            "maxTier": 5,
            "maxFootprintXZ": [max_sx_o, max_sz_o],
            "roadFace": str(info.get("road_face") or "south"),
            "templatesByTier": tiers_map_o,
        }

    manifest_doc = {
        "schemaVersion": 2,
        "slotDefinitions": {
            "innerSlots": inner_slots_out,
            "outerSlots": outer_slots_out,
        },
        "templates": templates,
    }
    write_json_utf8(bp_root / "manifest.json", manifest_doc)
    if not os.path.isfile(win_long_path(cfg_starfall / "buildings.json")):
        write_json_utf8(cfg_starfall / "buildings.json", _default_buildings_json())

    return {
        "ok": True,
        "nbt_files": len(copied_rel_paths),
        "json_blueprints": len(json_bps),
        "manifest_templates": len(templates),
        "inner_slots": len(inner_slots_out),
        "outer_slots": len(outer_slots_out),
    }


def main(argv: Sequence[str] | None = None) -> int:
    configure_utf8_stdio()
    parser = argparse.ArgumentParser(description="Sync pure .nbt blueprints and generate v2 manifest & buildings.json.")
    _ = parser.parse_args(argv)
    res = sync_blueprints()
    print(f"[OK] sync_blueprints: {json.dumps(res, ensure_ascii=False)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
