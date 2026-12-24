# Changelog

## v0.7.0-rc9 (Phase 6 旁觀者／創造模式鏡頭實體化修復版)
- **旁觀者與創造模式觀戰者可完整看見友軍／敵軍部隊與載具（`WarfrontSquadAiService`）**：修復 9 處鏡頭觀測／實體化／卸載與駐軍觸發迴圈（`spawnEnemyVehicle`、`minAlivePlayerDistXZ`、`spawnShuttleWithSquad`、`tick()` `hasAlivePlayer` 與 `unitPlayerD2`、`stepEnemyOutpostGarrisons`、`stepDaytimeFrontlineSkirmish`、`stepNightFrontlineSurge`、`resolveEnemyShuttleOffscreenRetreatGoal`）誤寫 `!sp.isSpectator()`，導致玩家切旁觀者飛巡戰線時所有部隊剛生成就轉為虛擬化且永遠不會實體化；抽離統一 `isOverworldObserver(sp, ow)`（`computeMinObserverDistSq`）專管鏡頭實體化與視距外邊界。
- **嚴格排除旁觀者／創造／倒地玩家受擊與誤佔點（`WarfrontSquadAiService` / `OutpostContestAndContractService`）**：`isValidOpponent` 明確排除旁觀者、創造與倒地玩家，防止敵軍向觀戰鏡頭開火；去程敵車遭遇判定與哨站環狀繞行維持排除旁觀者／創造；據點爭奪允許旁觀者於 `72m` 內抑制未實體化隱形駐軍，但不計入友軍人數也不觸發 `playerNear`。
- **順帶收斂 R8 審計微調**：圓形哨站正對角（`|delta| > 165°`）固定單側繞行方向防抖動、`entitiesLoaded` 邊界微推 `liquidAtNext` 改查半磚上方整格、`chunkPresent` 邊界微推左右肩部補齊 3 格淨空檢查。
- **備註**：此版本為多人連線實測用 **RC9 測試版**（`MASTER_WORKORDER.md` 尚未正式勾選 `[x] Phase 6`）。

## v0.7.0-rc8 (Phase 6 敵軍運兵車視距外撤退與步兵過橋／池塘／交戰防發呆版)
- **敵軍運兵車改為下車後掉頭往後方公路撤退並於視距外消失（`WarfrontSquadAiService`）**：修復 `resolveOffscreenEnemyHighwaySpawn` 將 `originStopId` 設為目標敵哨自己、導致下車返航時停在敵哨原地發呆（且 `<=160m` 防消失保護鎖住 4 分鐘）的根因；新增 `resolveEnemyShuttleOffscreenRetreatGoal` 自動挑選遠離玩家之視距外（`>=168m`）後方公路撤退點（若玩家追近撤退點則自動續選更遠路段），返航調頭放寬轉向率避免卡死；擴大離線公路搜尋範圍至 `2000m`、改落前哨外緣且禁止無公路荒野硬生載具；強化去程運兵車到達哨站外環即卸載與卡頓快卸，並修正非接駁戰鬥載具需具備射線淨空才於 `26m` 內停駐開火。
- **步兵過橋／淺水池塘／半磚尋路與交戰防發呆修復（`WarfrontSquadAiService`）**：`hasWalkableHeadroom` 嚴禁將液體（`cs.liquid()`）當成可站立淨空，避免橋旁編隊偏移踩入水底導致 `GroundPathNavigation` 拒絕過橋；`moveMobThrottled` 修正半磚樓梯座標向下取整 trap 與 0 進度 partial `Path` 假成功回圈，卡頓 `24t` 自動收攏至橋樑／公路中心線單列通行、`36t` 強制 `MoveControl` 推進、`88t` 安全跨過半磚台階；將小隊空白掃描冷卻改為每單位獨立（`UNIT_EMPTY_SCAN_TICK` / `UNIT_FOCUS_TARGET`），新增受擊反擊（`getLastHurtByMob()`）、目標超射程主動貼近、以及圓形前哨背對敵人時自動沿外環包抄掃掠（`findOpposingPerimeterSweepPoint`）；順手修正 R6 兩項 MEDIUM（`stepEnemyOutpostGarrisons` 僅回收 `<=32m` 隱形駐軍、`DawnStructureRestoreService` 跳過 `removedBoxes` 內之 `postDawnOrigList` 舊方塊）。
- **備註**：此版本為多人連線實測用 **RC8 測試版**（`MASTER_WORKORDER.md` 尚未正式勾選 `[x] Phase 6`）。

## v0.7.0-rc7 (Phase 6 哨站奪取換裝、視距外敵軍運兵車增援與隧道高低差防鎖敵版)
- **前哨站奪取雙向換裝重建（`BuildingEngineManager` / `OutpostContestAndContractService`）**：`flipOutpostOwnership` 改為同步呼叫 `swapOutpostFactionBlueprint`（並新增 `resolveSwappedOutpostBlueprint` 完整對應 `outposts/enemy_*` ↔ `outposts/friendly_*` 全部 28 套 T1–T5 藍圖），以 `<3ms/tick` 分幀排程重建為新陣營造型，修復 `T5`（`sizeY=18`）清高上限並重設完整度與殘影；失守時清除已渲染之原礦貨箱並暫停貨台同步直至重建完成；`WarfrontManager.onServerStarted` 新增 `retrofitMismatchedOutpostBlueprintsInWorld` 自動原地補建 RC6 既有存檔中已佔領但未換裝的前哨（免洗世界）。
- **敵軍改採視距外公路運兵車增援（`ConvoyRoadGraph` / `WarfrontSquadAiService`）**：`ConvoyRoadGraph.findRoute` 新增中段道路折線 3D 投影與雙向拼接，讓長公路／隧道中途生成或下車之載具與部隊精確沿公路中心線行駛（不再因距節點 `>110m` 斷路或橫切山體）；新增 `resolveOffscreenEnemyHighwaySpawn`（距所有存活玩家 `>=154m`），將白日巡邏、夜晚突擊、Heat Lv3 機槍皮卡與玩家已在視野內時的敵哨增援駐軍全部改由後方公路派運兵車開入前線，提高 `MAX_ENEMY_SHUTTLES = 6`；無玩家或 `>=180m` 視距外才保留虛擬駐軍防空城白嫖。
- **山區隧道高低差防跳頂與拋物線彈道防空瞄（`CompanionAiService` / `WarfrontSquadAiService`）**：重寫 `resolveWalkableGroundY` 採局部淨空掃描並在 `heightmap > refY + 6` 時嚴禁跳上隧道山頂／建築屋頂；新增 `clampOffsetToWalkableFloor` 約束編隊／下車／生成偏移落在隧道與道路可行地板；`CompanionAiService.resolveCleanBallisticAimY` 統一檢查 `0.78H / 0.90H / 0.50H` 直線與重力拋物線中點淨空，`findTargetForUnit` 排除高低差 `>3.5m` 或 `>20m` 無射線目標且不污染小隊集火快取，同高度無射線繞行限時 `60t`（`3s`）後冷卻 `100t` 恢復沿公路推進。
- **備註**：此版本為多人連線實測用 **RC7 測試版**（`MASTER_WORKORDER.md` 尚未正式勾選 `[x] Phase 6`）。

## v0.7.0-rc6 (Phase 6 基地建築 FIFO 施工修復、雙段機械化推進與公路接敵下車版)
- **修復基地建築遭 `hq_perimeter_job` 覆蓋抹除（`SlicedBuildScheduler`）**：RC5 `pickReadyJob` 依玩家距離與 `isOutpost` 排序執行 `HQ_BUILD` 佇列，導致 `hq_finalize_marker`（距離 0）與鄰近 `slot:*`/`gate:*`/`bastion:*` 搶在 `hq_perimeter_job` 整地清空氣（`minecraft:air`）前寫入，使完工後的基地設施被整地作業覆蓋抹平。改為 `HQ_BUILD` 嚴格 FIFO（即使當前游標區塊尚未載入也保留隊頭並非阻塞預載）、`SLOT_UPGRADE` 次之 FIFO，僅 `STREAM_BUILD` 啟用前哨／近玩家優先排序（全數未載入時退回隊頭預載不卡死）。
- **友軍雙段機械化推進（`HQ → 友軍前哨前緣下車 → 徒步推進敵軍前哨交火`）**：`stepFriendlyBarracksAutoWave` 與 `WarfrontSquadAiService` 新增 `resolveFriendlyShuttleStagingTargetId` / `resolveFriendlyInfantryAdvanceTargetId` / `resolveEffectiveInfantryTargetId`。友軍運兵車改於友軍前哨面向敵軍之**前側外環**（`r=20.5m`）卸載步兵，下車瞬間將步兵目標切換至對面敵軍前哨（保留 `originStopId` 供母哨遭奪時 `140m` 內自動回防），徹底解決友軍擠在友軍前哨發呆問題；並修正 `onOutpostOwnershipChanged` 雙向推線（奪取後繼續推進下一敵哨、失守後改派撤回或反擊）、`WarfrontManager.setSquadOrder`（切換非 `ASSAULT` 時清除殘留攻擊目標）與 `launchSpearhead`（自動對準敵軍前哨）。
- **圓形前哨禁區繞行、敵軍公路攔截下車與離屏虛擬駐軍**：`WarfrontDirectorLogic.KeepoutShape` / `appendKeepoutSafePath` 升級為 `49×49` 圓形前哨精確圓形禁區（`r=17.5m` 切向弧線 `R=21.0m` 繞行），徹底消除全 360° 斜角下車點卡死回傳空路徑問題（矩形 `HQ_SLOT`/`HQ_BASTION` 維持精確 AABB）；敵軍去程運兵車取消距終點 `28m` 限制，於離開出發點後公路上遭遇 `26m` 內友軍步兵／玩家／隨從即下車交火；`stepEnemyOutpostGarrisons` 允許對未實體化敵哨生成虛擬守軍防止離屏空城白嫖，待哨站完工才實體化，且前哨奪取時釋放殘餘敵軍駐軍不再孤兒化；補上 `128m–192m` 未 tick 載具乘客座標同步、主尋路與 80t 脫困共用 `28m -> 24m` 導航鉗制、`24m` 落後航點前向重投影與小隊／路線快取回收上限（`ROUTE_MEMO_CACHE <= 512`）；修正慢幀警告印出當幀耗時明細。
- **備註**：此版本為多人連線實測用 **RC6 測試版**（`MASTER_WORKORDER.md` 尚未正式勾選 `[x] Phase 6`），因 RC5 測試世界已有部分 HQ 建築遭整地覆蓋，本地採 `-WipeWorld` 備份舊檔後重開乾淨世界驗證。

## v0.7.0-rc5 (Phase 6 載具真實血量同步、防消失、固定進場錨點、施工防掩埋與敵軍暖機延遲修復版)
- **載具真實 `MaxHealth` 同步與防消失（Area 1）**：`WarfrontSquadAiService.materializeVehicle` 與 `tick()` 同步讀取並寫回 `VehicleEntity.getMaxHealth()`（修正 `fcp:fmtv` 實際 `73 HP` 被誤判低於 hardcoded `200 * 0.70 = 140` 而在基地原地踢人自爆返航消失）；新增 `LAST_VEHICLE_BASE_TICK` 主執行緒未 tick 區塊補推回退與非 ticking 步兵虛擬移動同步；採小隊 `40m` 聚類虛擬化距離，避免前後排分裂載入；載具取消實體化半徑放寬至視距上限 `192m`，返航接駁車需 `shuttleAgeTicks >= 80` 且 `<= 22.0m` 才算返抵，`outOfSight` 改採 3D 距離 `> 196m` 與 `SHUTTLE_RETURN_MAX_TICKS = 4800`；虛擬遭遇戰排除 `isShuttleApc`，接敵提前下車半徑收緊至 `28m`；`SuperbWarfareVehicleMixin` 客戶端座位覆寫保留既有順序回退；`WarfrontManager.launchSpearhead` 在 `HOLD_OUTPOSTS` 下自動對齊邊境友軍前哨目標。
- **固定進場錨點、前向航點投影與多邊形 HQ 邊界（Area 2）**：`resolveOutpostPointForUnit` 改以固定 `originStopId`（或 HQ 中心）決定進場方位，徹底消除 45° 扇區來回跳動；小隊路線快取改以 `(squadId, activeTargetId)` 共用固定目標錨點；路線更新 `syncUnitRouteGen` 改採線段投影尋找最近前向航點，不再歸零折返；`planGroundTacticalRouteOnSnapshot` 新增 `trimLeadingBackwardWaypoint` 剔除／投影後方起始節點；`SupplyConvoyManager.isInsideHqBounds` 升級為 `hullVertices` 多邊形判定；步兵 `carrotIdx` 收斂為 `wpIdx + 1`、`MAX_NAV_CALLS_PER_TICK` 提升至 `6`、失敗回退鉗制 `<= 5.0m` 並地面貼合、無路遠距改為每 `30t` 前推 `8.0m` 脫困。
- **分幀施工防掩埋與即時脫牆（Area 3）**：`SlicedBuildScheduler` 優先揀選區塊已載入之前哨與近玩家工程並持續非阻塞預載跳過之隊頭區塊；敵軍駐軍待 `op.materialized()` 才生成，所有戰鬥微移動目標皆套用全前哨禁區外推；`ChunkSectionBatchWriter.applyBatch` 與 `SupplyConvoyManager` 外環／露台完工時以單一合併髒 AABB 一次性抬升遭方塊掩埋之生物與載具（`liftBuriedEntitiesInBox`）；`WarfrontSquadAiService` 與 `CompanionAiService` 新增執行期 `mob.isInWall()` 即時脫困抬升。
- **敵軍暖機延遲、失守改派與混合計數（Area 4）**：`CoreCampaignManager.startCampaign` 延後敵軍首波白日巡邏至 `3600t (180s)`、夜襲 `1200t`，並賦予開局友軍前哨 `3600t` 保護期；白日巡邏重複冷卻調升至 `1600t (80s)`，`enemyRecaptureSeconds` 由 `25` 調升至 `45`（同步更新 `warfront.json`）；前哨易主呼叫 `WarfrontSquadAiService.onOutpostOwnershipChanged` 即時改派所有 `HOLD_OUTPOSTS` 友軍步兵與去程接駁車；`OutpostContestAndContractService` 採已載入＋未計數虛擬單位混合圓形計數，排除乘車乘客、殘骸與運兵卡車。
- **備註**：此版本為多人連線實測用 **RC5 測試版**（`MASTER_WORKORDER.md` 尚未正式勾選 `[x] Phase 6`）。

## v0.7.0-rc4 (Phase 6 雙向靠右會車、運動學平順隔離、長程運兵接駁與哨站交戰修復版)
- **運動學載具平順化與跨模組隔離（Area A）**：新增雙端通用 `FcpWallGuardMixin` 攔截 `frontline.combat.fcp.entity.vehicle.WallGuard.pushOutOfWalls`；`SuperbWarfareVehicleMixin` 停用運動學載具的 `preventStacking()`／`supportEntities()`（並於 `VehicleMotionUtilsMixin` 保護不被玩家載具推擠），將伺服端運動學更新移至 `Entity.baseTick()` 之後以保留 `xo/yo/zo/yRotO` 與輪胎轉角差值；`SupplyConvoyManager` 上坡改為單 tick 最高 `+0.16` 格平滑攀升（`>2.5` 格瞬移貼合）並將角點探針側寬縮至 `0.70m`，遇暫態阻礙（`0 < blockedTicks < 8`）減速續轉而非提早中止。
- **雙向靠右會車與統一右手法線符號（Area B）**：修正 `ConvoySplinePath.projectLocal` 與 `ConvoyKinematicsLogic.stepRppSplineTick` 右手法線統一為 Minecraft 座標系 `(-cos(yaw), -sin(yaw))`（`lateralOffsetD > 0` 嚴格靠右），拓寬走廊半寬為 `tier=0: 1.30m`／`tier>=1: 2.25m`；於 `ConvoyKinematicsLogic.evaluateTrafficInteraction` 整合全體地面運動學載具（補給車隊＋戰線載具）：基準靠右 `+0.65m`（端點 `10m` 漸縮歸零）、雙向對向會車平滑拉開至 `+1.30m`（HQ 主幹道 `+1.15m`）且限速 `<=0.32 b/t` 不急煞死鎖、窄 `5m` 支路／橋段入口禮讓、同向跟車按 `6.5..12.0m` 比例減速。
- **長程純運兵車接駁與安全區塊實體化（Area C）**：去程上限由 `2400t` 拉長為 `SHUTTLE_OUTBOUND_MAX_TICKS = 9600`（8 分鐘保險上限），運兵車提速至 `0.45 b/t` 實體／`0.48 b/t` 虛擬（裝甲矛頭 `0.34 b/t`），`UNIT_STUCK_SINCE_TICK` 改採未暫停活動 ticks 且禮讓交通時暫停計時（`400t` 真卡頓門檻）；運兵車改為純運輸（略過交火與 `26m` 停火、僅距目標 `65m` 內遇 `22m` 未乘車敵軍或車體 `<=70%` 才緊急下車）；擴增雙方運兵車上限至 `5/5`，友軍 `>65m` 滿載時改為 `100t` 重試不再讓步兵徒步走 `1,200m`；優先選用敞篷貨斗載具（`fcp:fmtv`／`fcp:hmmwv_cargo`）、移除敵軍 `sodayo_pick_up_hmg` 3 座回退、即時顯示載客數名稱（`§a[友軍運兵車 N/4]` -> `§7[返航運兵車 0/4]`），並讓 `launchSpearhead` 護衛步兵乘車出擊；全線改用 `areEntitiesLoaded` 與依 `simulationDistance` 鉗制之實體化半徑。
- **哨站交火、矮牆射線與反打轉修復（Area D）**：`SQUAD_FOCUS_TICK` 統一改用 `ow.getGameTime()`，提升 `MAX_TARGET_SCANS_PER_TICK = 8` 並優先鎖定可視步兵／玩家；排除無敵駕駛員與完整運兵車內乘客（同步修補 `MffsAllyFilter`／`CompanionAiService`）；`hasCleanLineOfSight` 與 `fireTaCZBulletFaction` 改以胸上 `0.78 * bbHeight`（越過 1 格沙袋）為主射線；補上 `target != null && !hasLos` `<=36m` 繞掩體追擊分支，移除射手／反甲無條件環繞平移並於架槍停步；以 `WarfrontDirectorLogic.advanceWaypointIndexLookahead` 防止 `carrotIdx` 切角卡航點；哨站戰術目標統一鎖定在 `r ∈ [18.5m, 21.5m]`（城牆外、`contestRadius=24m` 內）且依部隊來向分佈；友軍 `HOLD_OUTPOSTS` 與敵軍進攻小隊抵達後留在目標哨站交火／爭奪，不再自動翻轉返家。
- **備註**：此版本為多人連線實測用 **RC4 測試版**（`MASTER_WORKORDER.md` 尚未正式勾選 `[x] Phase 6`）。

## v0.7.0-rc3 (Phase 6 機械化接駁、真實交火與硬核醫療重構測試版)
- **真實雙向交火與 EasyNPC 7.21.0 屬性正規化（`NpcCombatNormalizer`）**：徹底覆寫 EasyNPC 預設不可變 `CombatAttributes`（`isInvulnerable=false`、`isAttackableByPlayers/Monsters/Factions=true`）、`InteractionAttributes`（`canBeHitByProjectile=true`、`isPushable=true`、`pushEntities=true`）、`MovementAttributes`（`isImmovable=false`）並以新複本同步至客戶端，清空 300-tick `LOOK_AT_*` 原生目標；放行玩家／友軍載具輾壓敵方 EasyNPC；`READY` 準備期全面鎖定敵我波次不提前開打。
- **機械化運兵車純接駁往返（Shuttle RTB）**：敵我小隊遠程調動改乘運兵車（`1` 名無敵駕駛員＋`4` 名士兵，鎖定 `STARFALL_WARFRONT_CTRL` 與 `starfall_wf_seat_1..4`，封鎖玩家上車、車體存活期間乘客免傷、毀車 40% 震盪彈射）；抵達哨站 `18m`、敵近 `28m`、車體 `<= 80%` 或逾時即安全分散下車並調頭返家回收；修正視距內虛擬乘客實體化上車、虛擬遭遇戰乘客保護、`launchSpearhead` 上限與接駁車解耦，以及駕駛員零孤兒清理。
- **2D 防重疊編隊、Lookahead 巡路與區域來回巡邏**：導入 `1.65m` 同陣營斥力與虛擬／實體共用 2D 編隊偏移；改採 `wpIdx + 2` Lookahead Carrot 取代 24-tick 強制瞬移卡頓；修正敵軍接駁小隊 `peerOutpostId` 指向友方目標點並以整隊 `flipSquadPatrolLeg` 同步翻轉巡邏路段，`/starfall squad order` 立即覆寫並清除舊巡邏鎖定。
- **陣營曳光彈分色與重武器 VFX**：透過客戶端 `"tacz:tracer_override"` 實裝俄系翠綠敵方曳光（`[75,255,110,255]`）vs 北約暖金友方曳光（`[255,210,95,255]`），修正 `+atan2` 初始彈道甩尾 180° 與 `1.15m` 槍口火光；RPG 恢復 3D 實體彈頭＋無破壞高爆濺射，載具補齊 LOS 控管之真實 TaCZ 機槍點射，迫擊砲新增 8 點紅塵預警環。
- **取消飽食度與硬核純醫療制**：全域鎖定 `foodLevel = 20, saturation = 0, exhaustion = 0`（無限衝刺不餓死）、隱藏 `FOOD_LEVEL` 飽食 HUD、永久關閉 `RULE_NATURAL_REGENERATION = false`；`ration_can` 轉型為可隨時飲用之「戰地醫療口糧」（`Regeneration I 8s`）。
- **一次拔除 6 個舊殘留模組與野生血月鎖死**：移除 `the-undead-revamped`、`appleskin`、`zombie-awareness`、`coroutil`、`improved-mobs`、`tenshilib`（`110 -> 104` 模組）及所有孤兒設定／語系檔，鎖死 `Enhanced-Celestials` 野生血月 `chance: 0.0` 並新增 `SpawnSuppressionHandler.onEntityJoinLevel` 封鎖結構內嵌野生敵怪。
- 備註：此版本為多人連線實測用 **RC3 測試版**（`MASTER_WORKORDER.md` 尚未正式勾選 `[x] Phase 6`），本地採 `-WipeWorld` 備份後重開乾淨世界實測；待試玩確認後再正式封版 `v0.7.0-phase6`。

## v0.7.0-rc2 (Phase 6 測試版更新)
- **戰車與敵我地面載具巡路重做**：導入獨立 `STARFALL_WARFRONT_CTRL` 運動學接管（與 Phase 3 補給車隊 `STARFALL_CONVOY_CTRL` 完全隔離，嚴禁玩家劫車且防止敵方載具穿透友軍護盾）；全面接軌 `ConvoyRoadGraph` 城內道路 → 四門隧道 → 野外公路 → 哨站外環純追蹤行駛，補齊精確 Liang-Barsky keepout 全盒角點繞行、無路 fail-closed 駐停防穿牆、`8.5m` 防疊車距、`26m` 交火駐停與快艇開放水域邊界保護。
- **友軍與敵軍步兵巡路重做**：修正出兵點避開屋頂與建築實心禁區、`STEP_HEIGHT = 1.25`、共用公路網航點雙列編隊推進；路網與路線規劃全數下放背景執行緒（含原子快照發布、epoch 防競態與 `10s` 無路負快取），並實裝嚴格 FIFO 等待最久優先之每 Tick `PathNavigation`／索敵分流節流（支援 `aiTickSliceStride 1..6` 熱重載，零飢餓且實測 `p95 < 3.0ms/tick`）與 24-tick 淨空防卡。
- **全天候戰線拉鋸戰與前哨常駐守軍**：友軍預設指令升級為 `HOLD_OUTPOSTS`（自動升級 RC1 舊存檔預設值，手動指令保留）、`T0` 兵營常備 `2` 隊 `8` 人／`45s` 波次；敵方 `T1–T5` 前哨外環常駐 `3–6` 名守軍（嚴格避開 `49x49`／`>=54m` 堡壘禁區，全滅 `180s` 冷卻防空城白嫖）；新增白天 `50s` 前線巡邏交火、夜晚縱深增援備援推進、視距外公路遭遇戰扣血與無線電熱點播報；`/starfall squad status` 與 `/starfall outpost status` 顯示即時交火熱點座標與守軍人數。
- 備註：此版本為多人連線實測用 **RC2 測試版**（`MASTER_WORKORDER.md` 尚未正式勾選 `[x] Phase 6`），待試玩確認後再正式封版 `v0.7.0-phase6`。

## v0.7.0-rc1 (Phase 6 測試版)
- 完成 **純現代軍工戰術敵軍體系與舊怪物模組精簡**（`suppressHostileMonsters: true` 永久鎖定；自 `mod_list.json` 移除 `mutant-monsters`、`enhanced-ai`、`insanelib` 3 個雙端怪物模組，總模組數 `113 -> 110`；保留 `enhanced-celestials` 血月天象視覺）。
- 完成 **友軍兵營常備戰術小隊與裝甲先鋒矛頭**（`WarfrontSquadAiService`、`WarfrontDirectorLogic`、`config/starfall/warfront.json`）：獨立於 Phase 5 個人隨從池，自動輪替 3 波步兵小隊（上限 16 人、視距外虛擬化），支援全隊指揮指令（`DEFEND_HQ` / `HOLD_OUTPOSTS` / `ASSAULT` / `RALLY`）與 `airpad_radar` 充能裝甲矛頭（`LAV-150` / `BMP-2`＋護衛步兵），並整合 `barracks_officer` 選單。
- 完成 **縱深戰線夜襲、血月跨線海空突襲與四難度天候災害**（`WeatherAndBloodMoonService`）：平日夜晚推進玩家高熱度戰線外圍敵據點；血月與海線側翼發動跨線直升機空降／快艇登陸；實裝離子風暴跳電（對接 `PowerGridLogic`）、濃霧偵測縮減、地磁干擾護盾減速與末日酸雨，並嚴守 AE2／CelesTech／MFFS／電力物流紅線執行受控攻城破損與遲滯損壞修復。
- 完成 **前哨站奪取／反撲拉鋸與白日 T1–T3 HVT 合約**（`OutpostContestAndContractService`）：支援前哨易主連動 180m 戰線走廊、補給車隊與砲塔即時斷電；開放三階獨立冷卻無敗懲 HVT 合約（軍官殲滅／雷達干擾站爆破／裝甲車隊攔截），全隊在線成員共享個人信用幣與科技核心獎勵，並完整接入 `CampaignSavedData` 與 `DawnStructureRestoreService`（`day_<N>_phase6.bin`）。
- 備註：此版本為多人連線實測用 **RC1 測試版**（`MASTER_WORKORDER.md` 尚未正式勾選 `[x] Phase 6`），待試玩確認後再正式封版 `v0.7.0-phase6`。

## v0.6.0 (Phase 5)
- 完成 **六兵種單兵戰術隨從衛隊**（`CompanionConfig`、`CompanionTacticsLogic`、`CompanionAiService`、`config/starfall/companions.json`）：以 EasyNPC 人形實體驅動真實 TaCZ `EntityKineticBullet` 實彈射擊（`rifleman` / `sapper` / `heavy` / `medic` / `marksman` / `at`；補齊 `headShot` 倍率、重力下墜提前量與 `PartEntity` 解包），獨立個人小隊上限（隨 `barracks_quarters` T0→T5 成長為 2→3→4→5→6→6，全服硬上限 24＋分片 `< 3ms/tick`）；支援掩體射擊／真實換彈、四向城門與 MFFS 護盾穿行、主動禮讓補給車隊（對接 `ConvoyMissionRecord` 真實車速／朝向與倒車扇形）、倒地玩家救援（醫療兵 5s 半血優先／他兵 10s 應急）、AT 安全球形濺射（含直擊非 `LivingEntity` `VehicleEntity`、零友傷零方塊破壞）、飛行載具跟隨傳送豁免與右鍵／Shift+右鍵控制（全面封鎖 EasyNPC 原生設定頁）。
- 完成 **五大基地專職商人 NPC 與三資源原子扣款分流**（`MerchantConfig`、`BaseMerchantService`、`config/starfall/merchants.json`）：依 HQ 內環設施門側安全區（避開 2m 道路網與流體）配置 `gunsmith`、`quartermaster`、`barracks_officer`、`medic_officer`、`vehicle_engineer`（無敵、防推歸位、零掉落、右鍵輸出 `ClickEvent` 選單）；嚴格分流個人軍火／隨從／補給僅扣個人信用幣，基地共用物資／砲塔／載具採個人優先＋公庫補足，並保留定翼噴射機封鎖（`BLOCK_ENTITY_DATA`）、全隊載具上限與滿血 0 費治療。
- 完成 **六職業 Curios 戰術背架與智慧一鍵補彈／補板**（`ClassLoadoutAndRefillService`、`rig_at` / `rig_marksman` 新資產與 `data/curios/curios/slots/class_rig.json` `"drop_rule": "ALWAYS_KEEP"`）：提供六職業差異化被動（醫療加速救援、重裝抗擊退、工兵急迫等），不增設第二層背包以完整保護 Phase 3 雙手搬運重箱規則；`/starfall shop refill` 透過 TaCZ `IGun` + `TimelessAPI` 依實際缺額與逐格剩餘容量（`headroom`）差額計費並以 `Inventory.save/load` 快照杜絕半套扣款與刷物。
- 完成 **持久化、黎明回溯與 20-TPS 最佳化**（`CompanionAndMerchantStore`、`CompanionAndMerchantManager`、`DawnDiffCodec` `day_<N>_phase5.bin`）：冷重啟依 UUID 原地認領零重複／零幽靈 NPC，接入 `DawnStructureRestoreService` 於 `core_zero` 完整回溯隨從編制／未載入 `needsRespawn` 座標與線上玩家職業背架；新增 `ensureAllMerchantsFast` / `rebindOrRespawnLoadedFast` 錯峰快路徑與 O(#convoys) UUID 查車，實戰 20 穩態戰鬥幀耗時 `< 3.0ms/tick`。

## v0.5.0 (Phase 4)
- 完成 **基地電網、備援電池與全網跳電系統**（`PowerGridLogic`、`DefenseConfig`、`DefenseStore`、`DefenseManager`、`config/starfall/defense.json`）：定義 `reactor_plant` T0–T5 供電曲線（120/300/600/1200/2500/5000 kW + 外環 `S6` 變電所 +100 kW），過載先消耗備援電池，耗盡或天災觸發全網一次性跳電（MFFS/CBC/TaCZ/AE2/停機坪同步離線，核心與基礎照明保留），支援 `/starfall power shed|reboot|battery|blackout` 降載合閘、穩壓與天災雙軌復電，並接軌 Phase 3 的 `OutpostLogisticsState.isStarved()` 斷補接點。
- 完成 **系統端現代軍工 CBC 防空／平射多方塊砲塔網**（`CbcTurretService`）：綁定 `HQ_BASTION` 稜堡頂部（T1+ 平射 AG、T2+ 防空 AA，依階級縮放座數／射程／DPS），程式組裝真實 `CannonMountBlockEntity`（含 Watchdog 指數退避自動復原、零友傷零地形毀損曳光彈幕），嚴格封鎖生存端對 `create:*` / `createbigcannons:*` / `ritchiesprojectilelib:*` 的取得／互動／破壞／活塞／爆炸並強制零掉落，且於降階／重載時強制執行上限與 T0 門檻。
- 完成 **TaCZ 自動砲塔供彈網**（`TaczTurretService`）：HQ 與正常補給前哨通電無限彈藥，斷補前哨切換有限殘彈倒數（預設 30 發）打光即停火、復補自動重置；自動同步 `TurretAllies`／`PlayerTargeting.NEVER` 零友傷、`balanced`/`ap`/`aa` 火控切換、全垂直射程索敵、未載入區塊保護（`areEntitiesLoaded`）、替換 UUID 回收與防拆零掉落。
- 完成 **MFFS 友軍穿行護盾（四門真實門盾＋核心小穹頂）**（`MffsShieldService`、`MffsAllyFilter`、`MffsForceFieldBlockImplMixin`）：補齊核心小穹頂 `dy=0..r` 貼地底環與 T1/T2 城門 `groundY` 門盾對齊；友軍玩家、NPC、補給車隊、友軍 `VehicleEntity`、砲塔、戰略貨箱與我方投射物無碰撞且零電擊傷害自由穿行（同步修補 `SupplyConvoyManager` 無實體碰撞掃描略過友方力場），阻擋敵方並預留 Phase 7 敵主堡排除介面；支援持久化 `pendingOrphanForceFields`、幾何雜湊短路與破壞／右鍵／爆炸／活塞防護。
- 完成 **HQ 四門智能感應雷區、B1 AE2 倉儲核心與停機坪服務**（`SmartMinefieldService`、`Ae2AndHelipadService`）：四門外圍對稱佈設 `portable_radar` 感應地雷（修正重複部署 +1 爬升、圓形觸發／傷害判定、零友傷零破壞、跳電最後一發與暫停重裝、持久化 `pendingClearMineCoords`）；B1 AE2 僅通電期間注入 FE／`IEnergyService` 並依階級單次配發儲存單元（核心防拆但 ME 終端開放個人存取，零無線礦池）；停機坪提供免費補油／充電與扣團隊金庫修補／機載補彈。
- 完成 **持久化、黎明回溯與哨站道路交界平順修補**：`DefenseStore` GZIP JSON 序列化進 `CampaignSavedData` 並接入 `DawnStructureRestoreService`（`day_<N>_defense.bin`，排除 `mffs:force_field` 混入稀疏差異，回溯排除黎明座標並重置 runtime 與補放地雷）；同步修補 `RoadNetworkPlanner`（`outpost_` 14m 引道與 `stationPins` 保留）與 `BuildingEngineManager`（`±8` 斜坡裙邊豁免），消除山地哨站環道交界 `>=2m` 高低差。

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
