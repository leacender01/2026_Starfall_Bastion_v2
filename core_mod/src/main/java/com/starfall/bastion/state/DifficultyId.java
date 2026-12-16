package com.starfall.bastion.state;

public enum DifficultyId {
    RELAXED("relaxed", "休閒前哨"),
    STANDARD("standard", "標準圍城"),
    NIGHTMARE("nightmare", "噩夢星蝕"),
    APOCALYPSE("apocalypse", "末日極端");

    private final String id;
    private final String zhLabel;

    DifficultyId(String id, String zhLabel) {
        this.id = id;
        this.zhLabel = zhLabel;
    }

    public String id() {
        return id;
    }

    public String zhLabel() {
        return zhLabel;
    }

    public static DifficultyId parseStrict(String raw) {
        if (raw == null) return null;
        String norm = raw.trim().toLowerCase();
        for (DifficultyId d : values()) {
            if (d.id.equals(norm)) return d;
        }
        return null;
    }

    public static DifficultyId fromId(String raw) {
        DifficultyId d = parseStrict(raw);
        return d != null ? d : STANDARD;
    }
}
