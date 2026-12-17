# Changelog

## v0.2.0 (Phase 1)
- 完成純 Java 極速施工與整地引擎（`ChunkSectionBatchWriter`、`SlicedBuildScheduler < 3ms/tick`、`ChunkMapUnloadLivelockMixin`）與雙軌外部藍圖載入（`.nbt` + `manifest.json` + `.json` + `buildings.json` + `/starfall reload` 原子熱重載）。
- 實作 8 步動態有機堡壘＋曲線多邊形圍牆（`CompoundLayoutPlanner`：T0 核心起手、T1–T5 槽位、四向城門、密閉檢查、無鐵絲網雉堞、角堡/門樓防穿牆與實心護坡底座）。
- 實作全域有機隨機散點（Poisson-Disk 前線哨站、2200–3000m 敵主堡外殼、地下/野外 POI 分流與旋轉 `"road"` 接孔齊平圍裙）及 5 階段物理工程路網（Gabriel 平面圖、1:5 限坡半磚、鋼桁架跨海/高架寬支架橋、襯砌隧道與雙向交叉/山坡零錯階收斂）。
- 接通 `DawnStructureRestoreService`（黎明建築狀態與 `day_<N>.bin` 稀疏差異回溯）及 `/starfall struct list|info|upgrade|materialize|sealcheck`，保留 `PROGRESSIVE_SITE` / `advanceSlotConstruction` 供 Phase 2 建築槌接軌。

## v0.1.0 (Phase 0)
- 初始化純 Java 核心重鑄版 `2026_Starfall_Bastion_v2`，徹底移除 KubeJS / Rhino / LootJS / PlayerRevive（底包 112 第三方模組 + `starfall_bastion` 核心模組，共 113 模組）。
- 建立 `CampaignSavedData` 強型別存檔、三資源帳本、最小化選址定錨指令與核心暫停／每日 06:00 黎明快照（僅 `core_zero` 回溯）。
- 實作純 Java 75 秒倒地救援（隊友 0 成本拉起、Shift 扛起、單人自救針）與防爆防消失「散兵坑遺物箱」復活機制。
- 接通薄地殼世界生成內建 Datapack、原版一般動物生成關閉、配方過濾與三資源戰利品規則，以及 Prism/Updater 發版與 `D:\server_v2` 部署管線。
