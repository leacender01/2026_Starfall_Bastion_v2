# Changelog

## v0.4.0 (Phase 3)
- 完成 **戰線哨站產礦、基地精煉與雙向維護費閉環**（`OutpostLogisticsLogic`、`LogisticsConfig`、`LogisticsStore`、`config/starfall/logistics.json`）：所有友方前哨站（T1–T5）依階級週期產出附純度 NBT 之實體原礦貨箱（`starfall_bastion:raw_ore_crate`），運抵 HQ 物流中心碼頭定時精煉入池，同時備妥維護補給箱（`starfall_bastion:upkeep_supply_crate`）送回前哨（斷補停產，補送後復產），完整支援 `/starfall reload`、冷重啟與 `core_zero` 黎明快照零刷物回滾。
- 完成 **實體雙手搬運、全重箱禁飛與全隊共用玩家車隊上限**：客戶端 3D 雙手抱箱渲染、強制收槍／緩速 II／防傳送偷雞、死亡／斷線三防落箱、飛行載具全面禁運所有重貨箱，以及隨 `airpad_radar` 擴充的全隊共用玩家車隊上限與 `/starfall fleet tow` 脫戰救援拖吊（載貨禁拖、阻路逾時自動拖回並原地落箱）。
- 完成 **純 Java 單軌補給車隊引擎**（`SupplyConvoyManager`、`ConvoyRoadGraph`、`ConvoySplinePath`、`ConvoyKinematicsLogic`、`ConvoyManeuverPlanner`）：智慧共用車隊池（最多 16 輛）、視距外純 Java 虛擬巡航、錯峰出車與防疊車、RPP 樣條追蹤與平路直線加速衝刺／C0 上坡轉彎漸進減速、Reeds-Shepp 倒車／三點調頭、斷路與 `MINE_SPUR_ROAD` 動態繞行／`HALTED_SOS` 搶修自動復行、哨站排隊上下貨與慢速 NPC 搬運節奏、3D 車斗貨箱 `[0..4]` 可視化與 AI 機槍無限彈藥。
- 完成 **全體友軍 EasyNPC 載具防踢與互動保護**（`SuperbWarfareVehicleMixin`、`priority=1500`）：雙端攔截 `interact`、`changeSeat`、`canAddPassenger` 與同步 `getEntityIndexOverride`，確保搬貨期間玩家上車仍鎖定 2 號機槍位且不踢下 0 號位駕駛 NPC；AI 車隊全面鎖定空手 Shift+右鍵載具 GUI、撬棍、命名牌與 `IVehicleInteract`，並鎖回運動學座標防止外部 `VehicleWallGuardMixin` 橫向拉扯。
- 完成 **HQ 城內道路持久化與野外橋梁分級平順重構**（`TerrainSiteScanner`、`CompoundLayoutPlanner`、`RoadNetworkPlanner`、`StructureRegistry`）：選址納入外環高低差並收回溫和分階（平原 `±4`、山地 `±10`），城內改採地形權重 3D A*、跨路線 `dy=0` 路口等高、單一高度場與持久化 3D 中心線（移除依賴區塊載入率的執行期掃描）並整合掉頭廣場；野外橋梁依跨水長度分級（`>=10` 格維持 3 格船隻淨空且平直等高、引道前移陸地；`<10` 格低矮平橋），移除橋面重力方塊 `gravel`、補齊橋邊路口半磚與鋼梁、對稱 48m 切塊裁切與 Stage C 共面貼合。

## v0.3.0 (Phase 2)
- 完成 **180m 動態戰線走廊**（`FrontlineCorridorLogic` / `CorridorEnforcementHandler`）：依 `StructureRegistry` 基地、友軍前哨與已完工連通路網／礦脈支路計算走廊邊界，落實野外高度鎖（一般方塊 `+4`、工事框架 `+8`）、敵軍據點禁建與水岩漿跨區防繞過。
- 完成 **建築槌／維修槌（Builder / Repair Hammer）**（`RepairHammerService`、`ConstructionHologramRenderer`、`HammerInputHandler`、`StarfallConstructionClientState`）：接通 `PROGRESSIVE_SITE` 槽位與前線漸進敲建、統一 `Shift+右鍵` 敲建／`右鍵` 選點預覽與 `PgUp`/`PgDn` 三段高度模式（貼地跟隨／水平鎖定Y／3D自由坡度）、`computeRoadColumns` 不平整斜坡支路鋪設、已完成支路上方加蓋沙袋／牆體、受損虛影批次修復、長按回收三資源守恆與 3 秒液壓載具翻正／維修，並以輕量 `RenderType.debugQuads()` 暴露面＋視錐剔除渲染未完工工地。
- 完成 **工兵戰術鏟／工兵斧**（`SapperToolService`、`SapperProtectionRules`、`TrenchGeometryLogic`）：多節點折線垂直／階梯戰壕開挖（附 `FORT_FRAME` 進度標記）、3×3 彈坑填平、薄地殼 `minCutY >= 50`／`y=48` 基岩紅線、植被與鐵絲網快清。
- 完成 **重型工兵貨箱與實體陣地**（`HeavyCrateDeploymentService`、`AmmoSupplyCrateBlockEntity`、`ArtilleryAmmoBoxMenu`）：外部 JSON 藍圖驅動散兵坑、防禦掩體箱（0 合金）、坐式重機槍（`fcp:empl_m2` 補彈與傷害防重複扣款）與野戰砲陣地（`fcp:empl_zis3` 純手動單發裝填與實體彈藥供應箱 AP/HE 購買按鈕），完整對接 `DawnStructureRestoreService` 與冷重啟 SFD3 持久化。
- 備註：`config/starfall/spawns.json` 暫維持 `suppressHostileMonsters: true`（便於 Phase 2–3 建造與物流測試，後續視自研 AI 敵人規劃再決定敵怪整合方式）。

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
