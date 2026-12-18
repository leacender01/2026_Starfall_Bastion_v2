# 星殞堡壘 v2（純 Java 核心重鑄版）總施工單 (MASTER_WORKORDER.md)

## 一、專案定位、獨立 Git 與新舊切割紅線
1. **獨立專案與獨立 Git 儲存庫**：
   - 獨立目錄：`packs/2026_Starfall_Bastion_v2`
   - 全新 GitHub Repository：`leacender01/2026_Starfall_Bastion_v2`（絕不與舊包共用 Git 歷史或 `packwiz` 更新網址）。
   - 舊包 `packs/2026_Starfall_Bastion` 與正式服 `D:\server` 僅作唯讀參考，嚴禁修改任何檔案。
2. **純 Java 單軌核心**：
   - 徹底移除 `kubejs`、`rhino`、`lootjs`、`playerrevive`（保留 `creativecore` 供 `ambientsounds` 依賴），底包為 **112 第三方模組 + 1 支純 Java 核心模組（共 113 模組）**。
   - 外部熱重載設定存於 `config/starfall/*.json`，提供 `/starfall reload` 秒級熱重載。
   - 玩家安裝包與本機正式服（`D:\server_v2`，Port `25565`，永不自動啟動）於 Phase 0 一次接通。

## 二、單線推進階段表（嚴禁跨階段同時施工，每階段獨立開新對話）
- [x] **Phase 0｜新 Git、安裝包管線、核心存檔與生死帳本**：初始化新專案與新 Git Repo、打通玩家安裝包匯出與正式服部署腳本、1 秒純 Java 單元快測框架；實作強型別 `CampaignSavedData`、最小化選址定錨開局、核心暫停與黎明快照回溯、純 Java 倒地救援／散兵坑遺物箱復活、三資源帳本、關閉原版一般動物生成。
- [x] **Phase 1｜建築系統重製**：Java 極速施工與整地引擎、外部藍圖載入器、空間邊界／掛載點註冊表 `StructureRegistry`，完成主基地（平原／山地／海基＋四向門＋槽位）、前哨站、敵主堡與多級道路網無感生成。
- [x] **Phase 2｜快速建造系統重製**：180m 戰線走廊判定、建築槌／維修槌（全息預覽、拉線築牆、受損虛影修復、支路鋪設、長按回收、載具翻正）、工兵鏟／斧與重貨箱（散兵坑／重機槍／野戰砲）架設。
- [ ] **Phase 3｜露天礦脈與純 Java 補給車隊**：R1/R2/R3 鑽礦機出箱、雙手搬箱、玩家車隊管理，移入純 Java 單軌版補給車隊（基地 A* 避障過門、斷路繞道與掉頭、哨站排隊上下貨動畫、3D 貨箱顯示、後座機槍位）。
- [ ] **Phase 4｜基地電網、護盾雷區與自動化砲塔網**：發電廠負載與跳電備援、系統端現代軍工 CBC 防空／平射砲塔、TaCZ 砲塔供彈網、MFFS 友軍穿行護盾、智能雷區、B1 AE2 倉儲與停機坪。
- [ ] **Phase 5｜隨從衛隊重製＋基地商人與職業裝備**：單兵戰術 AI（六兵種、跟隨／駐守／掩體射擊／換彈／過門不卡／主動讓車／倒地救援／召回）＋五大商人 NPC 與職業背包／智慧補彈商店。
- [ ] **Phase 6｜AI 團戰重做＋天候災害與三棲夜襲**：離子風暴／酸雨／血月迫擊砲與破障工兵、海陸空三棲夜襲；重做友軍兵營小隊 vs 敵軍戰術小隊大規模團戰（編隊、掩體推進拉扯、集火包抄、前哨奪取與反撲、白日合約）。
- [ ] **Phase 7｜敵方異變主堡（Citadel）與雙路線終局**：800–1200m 敵主堡（240m 防空火網、雙層護盾塔、駐軍與多階段 Boss）、恆星巨砲／軌道船塢、雙結局（信標堅守 180s 引導 Tier 5 核彈夷平 或 正面破盾拆核心）與 MVP 結算。
- [ ] **Phase 8｜無人機重製＋精簡版戰術空投／火力支援**：偵察標記無人機、3D 編隊護航戰鬥無人機、自動修繕無人機與主堡防空網互動；戰術手機／輪盤呼叫空投補給（避開基地內）、煙霧照明、火砲齊射與空降小隊。
- [ ] **Phase 9｜各種動畫全面掛載**：建築動態機構（防爆升降門、天車吊臂、電梯、旋轉雷達、發射井蓋＋環境音效）與敵我角色戰術動作（舉槍、蹲掩體、換彈、搬箱、倒地爬行、語音氣泡）一次綁定。
- [ ] **Phase 10｜原生 GUI 全接線與戰情室沙盤／HUD 收束**：所有 `client/*Screen.java` 直連 Java 封包狀態，完成沙盤、各終端介面、傳送地圖與波次預警 HUD。
- [ ] **Phase 11｜科技平衡重塑（壓軸封版）**：以 `config/starfall/balance/*.json` 統一調校 Tier 1–5 科技樹、三資源產出造價比、各單位／武器強度與「80% 基地前哨規模＋20% 天數」四難度曲線。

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
