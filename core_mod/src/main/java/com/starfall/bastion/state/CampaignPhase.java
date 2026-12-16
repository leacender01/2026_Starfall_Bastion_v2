package com.starfall.bastion.state;

public enum CampaignPhase {
    STAGING("staging", "選址待機"),
    READY("ready", "核心待啟動"),
    ACTIVE("active", "戰役進行中"),
    PAUSED("paused", "核心暫停"),
    VICTORY("victory", "戰役勝利");

    private final String id;
    private final String zhLabel;

    CampaignPhase(String id, String zhLabel) {
        this.id = id;
        this.zhLabel = zhLabel;
    }

    public String id() {
        return id;
    }

    public String zhLabel() {
        return zhLabel;
    }

    public static CampaignPhase fromId(String raw) {
        if (raw == null) return STAGING;
        String norm = raw.trim().toLowerCase();
        for (CampaignPhase p : values()) {
            if (p.id.equals(norm)) return p;
        }
        return STAGING;
    }
}
