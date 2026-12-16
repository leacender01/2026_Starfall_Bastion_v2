# Changelog

## v0.1.0 (Phase 0)
- 初始化純 Java 核心重鑄版 `2026_Starfall_Bastion_v2`，徹底移除 KubeJS / Rhino / LootJS / PlayerRevive（底包 112 第三方模組 + `starfall_bastion` 核心模組，共 113 模組）。
- 建立 `CampaignSavedData` 強型別存檔、三資源帳本、最小化選址定錨指令與核心暫停／每日 06:00 黎明快照（僅 `core_zero` 回溯）。
- 實作純 Java 75 秒倒地救援（隊友 0 成本拉起、Shift 扛起、單人自救針）與防爆防消失「散兵坑遺物箱」復活機制。
- 接通薄地殼世界生成內建 Datapack、原版一般動物生成關閉、配方過濾與三資源戰利品規則，以及 Prism/Updater 發版與 `D:\server_v2` 部署管線。
