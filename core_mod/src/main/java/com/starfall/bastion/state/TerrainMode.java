package com.starfall.bastion.state;

public enum TerrainMode {
    PLAINS("plains", "平原基地"),
    MOUNTAIN("mountain", "山地要塞"),
    SEA("sea", "海上平台");

    private final String id;
    private final String zhLabel;

    TerrainMode(String id, String zhLabel) {
        this.id = id;
        this.zhLabel = zhLabel;
    }

    public String id() {
        return id;
    }

    public String zhLabel() {
        return zhLabel;
    }

    public static TerrainMode parseStrict(String raw) {
        if (raw == null) return null;
        String norm = raw.trim().toLowerCase();
        for (TerrainMode t : values()) {
            if (t.id.equals(norm)) return t;
        }
        return null;
    }

    public static TerrainMode fromId(String raw) {
        TerrainMode t = parseStrict(raw);
        return t != null ? t : PLAINS;
    }
}
