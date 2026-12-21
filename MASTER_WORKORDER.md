# 星殞堡壘 v2（純 Java 核心重鑄版）總施工單 (MASTER_WORKORDER.md)

## 一、專案定位、獨立 Git 與新舊切割紅線
1. **獨立專案與獨立 Git 儲存庫**：
   - 獨立目錄：`packs/2026_Starfall_Bastion_v2`
   - 全新 GitHub Repository：`leacender01/2026_Starfall_Bastion_v2`（絕不與舊包共用 Git 歷史或 `packwiz` 更新網址）。
   - 舊包 `packs/2026_Starfall_Bastion` 與正式服 `D:\server` 僅作唯讀參考，嚴禁修改任何檔案。
2. **純 Java 單軌核心**：
   - 徹底移除 `kubejs`、`rhino`、`lootjs`、`playerrevive`、`mutant-monsters`、`enhanced-ai`、`insanelib`、`the-undead-revamped`、`zombie-awareness`、`coroutil`、`improved-mobs`、`tenshilib`、`appleskin`（保留 `creativecore` 供 `ambientsounds`、`enhanced-celestials`＋`corgilib` 供血月紅月天象），底包為 **103 第三方模組 + 1 支純 Java 核心模組（共 104 模組）**；永久鎖定 `suppressHostileMonsters: true` 轉型 100% 全自研現代軍事槍戰敵軍。
   - 外部熱重載設定存於 `config/starfall/*.json`，提供 `/starfall reload` 秒級熱重載。
   - 玩家安裝包與本機正式服於 Phase 0 一次接通；每次完成修改與驗證後，自動透過 `tools/deploy_live_server.ps1 -Confirm -Local`（讀取 `tools/local_deploy_targets.json`）一併部署至 `D:\server_v2`（Port `25565`，永不自動啟動）與本機 Prism 實例 `2026_Starfall_Bastion_v2`（保留玩家個人設定與地圖標記）。

## 二、單線推進階段表（嚴禁跨階段同時施工，每階段獨立開新對話）
- [x] **Phase 0｜新 Git、安裝包管線、核心存檔與生死帳本**：初始化新專案與新 Git Repo、打通玩家安裝包匯出與正式服部署腳本、1 秒純 Java 單元快測框架；實作強型別 `CampaignSavedData`、最小化選址定錨開局、核心暫停與黎明快照回溯、純 Java 倒地救援／散兵坑遺物箱復活、三資源帳本、關閉原版一般動物生成。
- [x] **Phase 1｜建築系統重製**：Java 極速施工與整地引擎、外部藍圖載入器、空間邊界／掛載點註冊表 `StructureRegistry`，完成主基地（平原／山地／海基＋四向門＋槽位）、前哨站、敵主堡與多級道路網無感生成。
- [x] **Phase 2｜快速建造系統重製**：180m 戰線走廊判定、建築槌／維修槌（全息預覽、拉線築牆、受損虛影修復、支路鋪設、長按回收、載具翻正）、工兵鏟／斧與重貨箱（散兵坑／重機槍／野戰砲）架設。
- [x] **Phase 3｜戰線哨站產礦、基地精煉、實體貨箱與純 Java 補給車隊**：取消野外鑽機改為全戰線友方前哨依階級（T1–T5）固定週期產出原礦貨箱（純度倍增）→ 運回 HQ 物流中心碼頭定時精煉入池 → 消耗物資備妥維護補給箱送回前哨（斷補停產）；實作雙手搬運、全重箱飛行載具禁運、全隊共用玩家車隊上限與脫戰拖吊（載貨禁拖）、以及純 Java 單軌補給車隊（12–16 輛共用池＋視距外虛擬巡航、HQ 2D A* 避障過門、斷路／MINE_SPUR_ROAD 繞行與倒車／三點調頭、哨站排隊上下貨動畫、3D 車斗貨箱 `[0..4]`、Seat 2 玩家機槍位、冷重啟與黎明快照回溯）。
- [x] **Phase 4｜基地電網、護盾雷區與自動化砲塔網**：發電廠負載與跳電備援、系統端現代軍工 CBC 防空／平射砲塔、TaCZ 砲塔供彈網、MFFS 友軍穿行護盾、智能雷區、B1 AE2 倉儲與停機坪。
- [x] **Phase 5｜隨從衛隊重製＋基地商人與職業裝備**：單兵戰術 AI（六兵種、跟隨／駐守／掩體射擊／換彈／過門不卡／主動讓車／倒地救援／召回）＋五大商人 NPC 與職業背包／智慧補彈商店。
- [ ] **Phase 6｜AI 團戰重做＋天候災害與縱深戰線夜襲**：全自研現代槍戰敵軍（永久 `suppressHostileMonsters: true`、拔除 `MutantMonsters`/`EnhancedAI`/`InsaneLib`/`UndeadRevamp2`/`ZombieAwareness`/`CoroUtil`/`ImprovedMobs`/`TenshiLib`/`AppleSkin` 精簡為 104 模組）；友軍兵營 2F-Plus（三波自動輪替＋載具機庫儲能裝甲矛頭）vs 敵軍熱區拉鋸與前哨真實雙向易手；縱深戰線模式（平時夜晚前哨加強推線＋血月越線空海特襲；未來獨立守城模式另案開發）；四難度天候災害（離子風暴／濃霧／地磁干擾／酸雨）與迫擊砲／破障工兵可控破口（`<50%` 失能、`>=75%` 維修槌恢復，紅線禁炸 AE2/CelesTech/發射台/道路/電網）；白日 T1–T3 HVT 高價值合約（無每日總上限＋分階獨立 CD＋科技階段解鎖）。
- [ ] **Phase 7｜敵方異變主堡（Citadel）與雙路線終局**：800–1200m 敵主堡（240m 防空火網、雙層護盾塔、駐軍與多階段 Boss）、恆星巨砲／軌道船塢、雙結局（信標堅守 180s 引導 Tier 5 核彈夷平 或 正面破盾拆核心）與 MVP 結算。
- [ ] **Phase 8｜無人機重製＋精簡版戰術空投／火力支援**：偵察標記無人機、3D 編隊護航戰鬥無人機、自動修繕無人機與主堡防空網互動；戰術手機／輪盤呼叫空投補給（避開基地內）、煙霧照明、火砲齊射與空降小隊。
- [ ] **Phase 9｜各種動畫全面掛載**：建築動態機構（防爆升降門、天車吊臂、電梯、旋轉雷達、發射井蓋＋環境音效）與敵我角色戰術動作（舉槍、蹲掩體、換彈、搬箱、倒地爬行、語音氣泡）一次綁定。
- [ ] **Phase 10｜原生 GUI 全接線與戰情室沙盤／HUD 收束（鎖定「路線 A」雙端同源預覽架構）**：依循 `01_blueprint/DESIGN.md` 規範（0 外部 UI 模組依賴），先以鎖定 Scale 3 (`640×360`)／Scale 2 (`960×540`) 且共用 5 大繪圖原語之 HTML5 `<canvas>` 預覽工作台完成 `<0.1s` 免開機視覺與動畫定案（禁失真 CSS-DOM），搭配 SVG 自動烘焙 `2×/3×` 高 DPI `nine_slice` 戰術切角貼圖、浮點 `preciseBlit`、4 頂點全息漸層／柔光、`PoseStack` 多層字級與 `140ms easeOutCubic` 微動畫升級 `StarfallChiralBaseScreen`（支援 `F3+T` 秒級熱重載與開發期 JBR 21 HotSwap），將全部 29 支 `client/*Screen.java` 與波次／戰術 HUD 直連強型別 Java `CustomPacketPayload` 狀態並通過雙端 `auditScreenBounds()` 與 4090 VQA。
- [ ] **Phase 11｜科技平衡重塑（壓軸封版）**：以 `config/starfall/balance/*.json` 統一調校 Tier 1–5 科技樹、三資源產出造價比、各單位／武器強度與「80% 基地前哨規模＋20% 天數」四難度曲線。

### 附記：Phase 10 既定遊戲內 UI 架構決策（路線 A ＋ `01_blueprint/DESIGN.md`）
- **選型原因**：相較 `LDLib2`（需新增 LGPL-3.0 外部依賴、破壞 `StarfallImeGuardClient` 繁中 `EditBox` 偵測、且無免開機預覽）、WebView / `MCEF`（分發體積暴增與顯存／光影風險）與失真 CSS-DOM 預覽，**路線 A** 以 **0 額外 UI 模組依賴**維持 2 秒純 Java `javac --release 21 -proc:none` 編譯、100% 相容 `zh_tw` IME 與 `Iris 1.8.12 (ComplementaryUnbound)` 光影，提供 `<0.1s` 免開機 1:1 視覺預覽，並直接沿用 `01_blueprint/reference_screens/*.java` 全部 29 支既有骨架。
- **施工紀律**：Phase 6～9 期間嚴禁提前建置預覽台或修改 `core_mod/` GUI 程式碼；進入 **Phase 10** 時，必須先讀取 `01_blueprint/DESIGN.md` 作為唯一設計系統與實作契約。

## 三、階段封版紀錄 (Phase Seal Log)

### Phase 0 (`v0.1.0-phase0`)
- **GitHub Repo**：`leacender01/2026_Starfall_Bastion_v2`（Tag：`v0.1.0-phase0`、`packwiz` Pages：`https://leacender01.github.io/2026_Starfall_Bastion_v2/`）
- **核心入口模組 (`com.starfall.bastion`)**：`StarfallBastionMod`、`registry.StarfallRegistry`、`state.CampaignSavedData`、`core.{CoreCampaignManager, DownedAndRelicManager, DownedLogic, SitePlanner, LedgerState, SpawnSuppressionHandler, RecipeFilterService, LootFilterHandler, StarfallUpdateChecker}`、`config.StarfallConfig`、`command.StarfallCommands`
- **工具鏈 (`tools/`)**：`build_core_mod.py`、`build_pack.py`、`run_unit_tests.py`、`export_github_release.py`、`deploy_live_server.ps1`、`update_server.ps1`
- **Phase 1 預留掛鉤**：`CampaignSavedData.hqAnchor` / `citadelAnchor`（定址鎖定點）、`CoreCampaignManager.registerDawnRestoreHook(...)`（建築/結構與環境黎明復原掛鉤）
- **驗證紀錄**：193/193 純 Java 單元測試全綠、4/4 獨立 NeoForge 1.21.1 伺服器隔離探針（含冷重啟持久化與 3 種子）通過、`R1–R5` 盲測審查收斂至 `0 CRITICAL / 0 HIGH`，且本機 `D:\server_v2` 與 Prism 實例實測通過。

### Phase 1 (`v0.2.0-phase1`)
- **新增模組 (`com.starfall.bastion.building.*` 與 `mixin`)**：`BuildingConfig`、`BlueprintManifest`、`NbtBlueprintCache`、`TerrainGrid`、`TerrainSiteScanner`、`CompoundLayoutPlanner`、`WorldLayoutPlanner`、`RoadNetworkPlanner`、`StructureRegistry`、`BuildingEngineManager`、`ChunkSectionBatchWriter`、`SlicedBuildScheduler`、`DawnDiffCodec`、`DawnStructureRestoreService`、`Phase1WorldSelftest`、`mixin.ChunkMapUnloadLivelockMixin`
- **資產與工具**：`tools/sync_blueprints.py`、`config/starfall/buildings.json`、`config/starfall/blueprints/{manifest.json,json/*.json,nbt/**/*.nbt}`、`tests_e2e/run_phase1_probe.py`、`Phase1UnitTests.java`
- **Phase 2 預留接點**：`StructureRegistry.ConstructionMode.PROGRESSIVE_SITE` 與 `BuildingEngineManager.advanceSlotConstruction(server, slotId, blockBudget)`（槽位 T0→T5 漸進施工與建築槌對接）、`StructureRegistry` 全建築/道路邊界查詢、`DawnStructureRestoreService` 黎明前/後工事復原邊界
- **驗證紀錄**：193 項 Phase 0 + 8,052,765 項 Phase 1 純 Java 單元測試全通過、4/4 獨立 NeoForge Phase 1 隔離探針（PLAINS/冷重啟/MOUNTAIN/SEA，`p95Ms` `0.622–1.645ms`、`bad_lines=0`）與 4/4 Phase 0 隔離探針（`bad_lines=0`）全綠、第三輪盲測審查收斂至 `0 CRITICAL / 0 HIGH`，本機 `D:\server_v2` 與 Prism 實例實測完成。

### Phase 2 (`v0.3.0-phase2`)
- **新增與核心模組 (`com.starfall.bastion.construction.*`、`client.*`、`network.*`)**：`ConstructionConfig`、`ConstructionLedgerLogic`、`FieldConstructionStore`、`FrontlineCorridorLogic`、`CorridorEnforcementHandler`、`RepairHammerService`、`SapperToolService`、`SapperProtectionRules`、`TrenchGeometryLogic`、`HeavyCrateDeploymentService`、`AmmoSupplyCrateBlockEntity`、`ArtilleryAmmoBoxMenu`、`ConstructionHologramRenderer`、`HammerInputHandler`、`StarfallConstructionClientState`、`Phase2WorldSelftest`，以及 5 支同步封包（`C2SHammerModePayload`、`C2SShovelActionPayload`、`S2CHammerStatePayload`、`S2CShovelStatePayload`、`S2CDamagedGhostsPayload`）。
- **外部設定、藍圖與測試資產**：`config/starfall/construction.json`、`config/starfall/blueprints/json/{field_foxhole,field_fort_bunker,field_mg_pit,field_artillery_pit}.json`、`Phase2UnitTests.java`、`tests_e2e/run_phase2_probe.py`。
- **Phase 3 接軌重點**：`MINE_SPUR_ROAD` 連通延展 180m 走廊與路面上方築牆共容、`FieldConstructionStore` ＋ `DawnDiffCodec`（SFD3）持久化與 `core_zero` 黎明復原邊界；`config/starfall/spawns.json` 的 `suppressHostileMonsters` 暫維持 `true` 供 Phase 3 露天採礦與補給車隊開發測試（後續評估自研敵人 AI 替代原版／怪物模組）。
- **驗證紀錄**：`193` 項 Phase 0 + `8,052,765` 項 Phase 1 + `240` 項 Phase 2 純 Java 單元測試全通過；Phase 2（4/4，含 `slopedRoads=ok, wallOnRoad=ok`、`mountain`、`sea`）、Phase 1（4/4）、Phase 0（4/4）隔離探針全數 `ok=True, bad_lines=0`；`R1–R11` 盲測審查收斂至 `0 CRITICAL / 0 HIGH`，本機 `D:\server_v2` 與 Prism 實例實測由使用者驗收確認。

### Phase 3 (`v0.4.0-phase3`)
- **新增與核心模組 (`com.starfall.bastion.logistics.*`、`mixin.*`、`client.*`、`network.*`)**：`LogisticsConfig`、`LogisticsStore`、`OutpostLogisticsLogic`、`FleetPolicyLogic`、`PlayerFleetService`、`PhysicalCargoCarryService`、`RawOreCrateBlockEntity`、`HqAStarPlanner`、`ConvoyRoadGraph`、`ConvoySplinePath`、`ConvoyKinematicsLogic`、`ConvoyManeuverPlanner`、`ConvoyVehicleAccess`、`VehicleHooks`、`SupplyConvoyManager`、`Phase3WorldSelftest`，以及 `mixin.{SuperbWarfareVehicleMixin, SuperbWarfareInventoryToolMixin, VehicleMotionUtilsMixin}`、`client.{LogisticsCarryAndCargoRenderer, StarfallLogisticsClientState}` 與 `network.{S2CCarryStatePayload, S2CVehicleCargoPayload}`。
- **外部設定、資產與測試**：`config/starfall/logistics.json`、`raw_ore_crate` / `upkeep_supply_crate` 方塊與材質、`Phase3UnitTests.java`、`tests_e2e/run_phase3_probe.py`。
- **HQ 路網、車隊與野外橋梁重構**：
  - `TerrainSiteScanner` 納入 `120–225m` 外環高低差評分；`BuildingConfig` 收回溫和分階（`maxPlainsSlotDeltaY=4`、`maxMountainSlotDeltaY=10`）；`CompoundLayoutPlanner` 採地形權重 3D A*、跨路線路口 `dy=0` 等高、單一高度場柵格化並持久化城內道路 3D 中心線進 `StructureRegistry`（移除依賴區塊載入率的 `getOrScanHqRoadCells`）與整合 `ae2_logistics_center` 掉頭廣場。
  - `SupplyConvoyManager` / `ConvoySplinePath` / `ConvoyKinematicsLogic`：錯峰單車出車、防疊車、平路直線加速衝刺與 C0 上坡／轉彎漸進減速、慢速 NPC 搬運節奏、AI 機槍無限彈藥、修復返程撞牆 `+8m` 前向拼接與四門總成本選門，並以 `SuperbWarfareVehicleMixin`（`priority=1500`）鎖回權威運動學座標防止外部 `VehicleWallGuardMixin` 橫向拉扯。
  - 全體友軍 EasyNPC 駕駛載具雙端防踢防搶座（`interact`、`changeSeat`、`canAddPassenger`、`getEntityIndexOverride` 同步鎖定 2 號機槍位，AI 車隊一併封鎖 `IVehicleInteract`／撬棍／命名牌／`openMenu`）。
  - `RoadNetworkPlanner`：跨水橋梁分級（`>=10` 格維持 3 格船隻淨空且平直等高、引道前移陸地；`<10` 格低矮平橋）、移除 T1 橋面重力方塊 `gravel`、修補 `bridge && isEdge && junction && isStep` 漏半磚與鋼梁、`BIT_SEAM_TANGENT=256` 對稱 48m 切塊裁切與 Stage C 逐點共面貼合。
- **Phase 4 預留接點**：`OutpostLogisticsState.isStarved()` 降能／降防接點、全體友軍 EasyNPC 載具防踢護欄（預留護衛／巡邏載具）、`config/starfall/spawns.json` 暫維持 `suppressHostileMonsters: true`。
- **驗證紀錄**：`193` 項 Phase 0 + `12,933,038` 項 Phase 1 + `240` 項 Phase 2 + `397` 項 Phase 3 純 Java 單元測試全通過（含全圖 48m 接縫 `<= 0.5`、零懸空重力方塊與真實 `VehicleEntity.interact`/`changeSeat` 回歸）；Phase 3（4/4）與 Phase 1（4/4）隔離世界探針全數 `ok=True, bad_lines=0`、零 Starfall Mixin 警告；`R1–R7` 盲測審查與 4 大系統重構收斂，且由使用者實玩驗收確認。

### Phase 4 (`v0.5.0-phase4`)
- **新增與核心模組 (`com.starfall.bastion.defense.*`、`mixin`)**：`DefenseConfig`、`DefenseStore`、`PowerGridLogic`、`DefenseTargetingLogic`、`MffsAllyFilter`、`MffsShieldService`、`SmartMinefieldService`、`CbcTurretService`、`TaczTurretService`、`Ae2AndHelipadService`、`DefenseManager`、`Phase4WorldSelftest` 與 `mixin.MffsForceFieldBlockImplMixin`。
- **整合與實玩修補**：`StarfallConfig`、`CampaignSavedData`、`DawnDiffCodec`（`day_<N>_defense.bin`）、`DawnStructureRestoreService`（排除 `mffs:force_field` 混入稀疏差異）、`StarfallBastionMod`（純 `/starfall` 指令控制、零終端右鍵事件）、`StarfallCommands`（`/starfall power|defense|reload|selftest phase4` 與 `pendingDawnRestoreDay` 守衛）；`SupplyConvoyManager`（無實體碰撞／地表掃描略過友方 MFFS 力場）；`RoadNetworkPlanner`（`outpost_` 14m 引道與 `stationPins` 保留）＋ `BuildingEngineManager`（`±8` 斜坡裙邊豁免）消除道路與哨站環道交界高低差。
- **外部設定與測試資產**：`config/starfall/defense.json`、`Phase4UnitTests.java`、`tests_e2e/run_phase4_probe.py`。
- **Phase 5 預留接點**：`DefenseTargetingLogic` 統一目標篩選 API（供 Phase 6 夜襲／空襲接軌）、`MffsAllyFilter` 敵主堡護盾區排除介面（供 Phase 7 接軌）、`config/starfall/spawns.json` 暫維持 `suppressHostileMonsters: true`（原生 GUI 與現場終端右鍵接線留待 Phase 10）。
- **驗證紀錄**：`193` 項 Phase 0 + `12,918,225` 項 Phase 1（含山地哨站環道交界零 `>=2m` 斷崖回歸）+ `240` 項 Phase 2 + `397` 項 Phase 3 + `67` 項 Phase 4 純 Java 單元測試全通過；Phase 4 多地形隔離探針（4/4：`plains_part1`、`plains_part2_restart`、`mountain`、`sea`，含真實 SuperbWarfare 載具停機坪計費、`domeBaseRing=136` 與 `convoyGateClear=true`）與 Phase 3 迴歸探針（4/4）全數 `ok=True, bad_lines=0`；`R1–R9` 盲測審查收斂至 `0 CRITICAL / 0 HIGH`，實玩兩輪修補（小穹頂底環／車隊穿門與哨站環道高低差）通過並經使用者確認封版。

### Phase 5 (`v0.6.0-phase5`)
- **新增與核心模組 (`com.starfall.bastion.companion.*`)**：`CompanionConfig`、`MerchantConfig`、`CompanionAndMerchantStore`、`CompanionTacticsLogic`、`CompanionAiService`、`BaseMerchantService`、`ClassLoadoutAndRefillService`、`CompanionAndMerchantManager`、`Phase5WorldSelftest`。
- **整合與關鍵修補**：`StarfallBastionMod`（補 `EntityHurtByGunEvent.Pre` LOW 優先級載具 AT 濺射、`EntityKillByGunEvent`、`AmmoHitBlockEvent`、`PlayerRespawnEvent`）、`StarfallCommands`（`/starfall guard|shop|class|reload|selftest phase5`）、`StarfallConfig`、`StarfallRegistry`（新增 `rig_at` / `rig_marksman`）、`CampaignSavedData`、`DawnDiffCodec`（`day_<N>_phase5.bin`）、`DawnStructureRestoreService`、`DownedAndRelicManager`（`aiMedicReviveStep` 與醫療背架救援加速）、`LogisticsStore` / `SupplyConvoyManager`（`transient boolean reversing` 與真實車速／朝向禮讓契約）；修正 `EntityInteractSpecific` 真實客戶端封包攔截與倒地副手自救針、`EntityKineticBullet.headShot` 倍率、`PartEntity` 解包、未載入 `needsRespawn` 黎明座標還原與錯峰快路徑最佳化。
- **外部設定、資產與測試**：`config/starfall/{companions,merchants}.json`、`rig_at` / `rig_marksman` 模型貼圖語系、`data/curios/curios/slots/class_rig.json`（`"drop_rule": "ALWAYS_KEEP"`）、`data/curios/curios/entities/starfall_player.json`、`data/curios/tags/item/class_rig.json`、`Phase5UnitTests.java`、`tests_e2e/run_phase5_probe.py`。
- **Phase 6 預留接點**：`CompanionAiService` / `CompanionAndMerchantStore` 單兵與個人編制接口、`MffsAllyFilter.isExplicitEnemy` 敵我分類契約、五大商人 `ClickEvent` 過渡選單（原生 GUI 留待 Phase 10）；`config/starfall/spawns.json` 暫維持 `suppressHostileMonsters: true`（待 Phase 6 開啟夜襲與大規模 AI 團戰）。
- **驗證紀錄**：`193` 項 Phase 0 + `12,918,225` 項 Phase 1 + `240` 項 Phase 2 + `397` 項 Phase 3 + `67` 項 Phase 4 + `58` 項 Phase 5 純 Java 單元測試全通過；Phase 5（4/4，含真實飛行 TaCZ 子彈實戰擊殺 200-HP 目標、真實 `superbwarfare:truck` AT 濺射、未載入黎明回溯與 20 穩態戰鬥幀 `< 3.0ms/tick`）、Phase 4（4/4）與 Phase 3（4/4）隔離探針全數 `ok=True, bad_lines=0`；`R1–R7` 盲測審查收斂至 `0 CRITICAL / 0 HIGH`（R7 紀錄 2 項非阻斷 MEDIUM 留作後續順手最佳化），經使用者實機測試確認封版。
