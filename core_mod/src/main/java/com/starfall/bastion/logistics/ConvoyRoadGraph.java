package com.starfall.bastion.logistics;

import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.construction.FieldConstructionStore;
import com.starfall.bastion.construction.FrontlineCorridorLogic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Pure-Java road network graph and weighted Dijkstra router combining Phase 1 ROAD_SEGMENTs
 * with completed Phase 2 MINE_SPUR_ROADs, HQ gate portals, and outpost approach bays.
 */
public final class ConvoyRoadGraph {
    public record RoadNode(String id, double x, double y, double z, String kind) {}

    public record RoadEdge(
            String edgeKey,
            String fromNodeId,
            String toNodeId,
            int roadTier,
            int width,
            double lengthMeters,
            boolean isSpur,
            List<double[]> polyline
    ) {}

    public record RouteResult(
            boolean reachable,
            List<double[]> waypoints,
            List<String> edgeKeys,
            List<Integer> edgeTiers,
            double totalCost,
            String entryGateId
    ) {}

    private static final double NODE_MERGE_TOL_M = 2.5;
    private static final double NODE_MERGE_Y_TOL_M = 4.0;
    private static final double TAP_TOL_M = 4.5;
    private static final double OUTPOST_TAP_TOL_M = 6.0;
    private static final double BYPASS_CONNECT_CHECK_M = 120.0;
    private static final double BYPASS_COST_MULT = 1.35;
    private static final double BYPASS_CHAMFER_M = 3.5;

    private record TapPoint(
            String sourceRoutePrefix,
            String sourceEntryId,
            boolean isSpur,
            boolean isOutpostTap,
            double x,
            double y,
            double z
    ) {}

    private final Map<String, RoadNode> nodes = new LinkedHashMap<>();
    private final Map<String, RoadEdge> edges = new LinkedHashMap<>();
    private final Map<String, List<RoadEdge>> adj = new LinkedHashMap<>();
    private final Set<String> damagedEdgeKeys = new HashSet<>();
    private final Set<Long> hqRoadCells2m = new HashSet<>();
    private boolean hasHqInternalRoads = false;

    private ConvoyRoadGraph() {}

    public static ConvoyRoadGraph build(
            StructureRegistry reg,
            FieldConstructionStore fieldStore,
            LogisticsStore logisticsStore
    ) {
        ConvoyRoadGraph g = new ConvoyRoadGraph();
        if (reg == null) return g;

        // 1. Collect all usable road entries (exterior ROAD_SEGMENTs + completed MINE_SPUR_ROADs + persisted HQ_INTERNAL_ROADs)
        List<StructureRegistry.StructureEntry> rawRoads = new ArrayList<>();
        List<StructureRegistry.StructureEntry> hqRoads = new ArrayList<>();
        List<int[]> keepouts = new ArrayList<>();
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    || e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
                keepouts.add(OutpostLogisticsLogic.innerFortressKeepoutBox(e));
            } else if (e.kind() == StructureRegistry.StructureKind.CITADEL_SHELL
                    || e.kind() == StructureRegistry.StructureKind.POI) {
                keepouts.add(new int[]{e.minX(), e.minZ(), e.maxX(), e.maxZ()});
            } else if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT
                    || e.kind() == StructureRegistry.StructureKind.HQ_BASTION) {
                keepouts.add(new int[]{e.minX() - 1, e.minZ() - 1, e.maxX() + 1, e.maxZ() + 1});
            }
            if (e.roadCenterline() == null || e.roadCenterline().isEmpty()) continue;
            if (e.kind() == StructureRegistry.StructureKind.ROAD_SEGMENT) {
                rawRoads.add(e);
            } else if (e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD) {
                if (e.materialized() || e.buildState() == StructureRegistry.BuildState.COMPLETED) {
                    rawRoads.add(e);
                }
            } else if (e.kind() == StructureRegistry.StructureKind.HQ_INTERNAL_ROAD) {
                hqRoads.add(e);
            }
        }

        // 2. Register explicit semantic HQ gate and friendly outpost nodes (NEVER radius-merged!)
        List<TapPoint> tapPoints = new ArrayList<>();
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() == StructureRegistry.StructureKind.HQ_GATE) {
                double gx = (e.minX() + e.maxX()) * 0.5 + 0.5;
                double gz = (e.minZ() + e.maxZ()) * 0.5 + 0.5;
                double gy = e.originY() + 1.0;
                g.createExplicitNode("hq_gate:" + e.id(), gx, gy, gz, "HQ_GATE:" + e.id());
            } else if (e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY) {
                LogisticsStore.OutpostLogisticsState op = logisticsStore != null ? logisticsStore.getOutpost(e.id()) : null;
                double bx = op != null ? op.bayX : ((e.minX() + e.maxX()) * 0.5 + 0.5);
                double by = op != null ? op.bayY : (e.originY() + 1.0);
                double bz = op != null ? op.bayZ : ((e.minZ() + e.maxZ()) * 0.5 + 0.5);
                String bayNode = g.createExplicitNode("op_bay:" + e.id(), bx, by, bz, "OUTPOST:" + e.id());
                if (op != null && (Math.abs(op.roadJoinX) > 1e-3 || Math.abs(op.roadJoinZ) > 1e-3)) {
                    String appNode = g.createExplicitNode("op_app:" + e.id(), op.approachX, by, op.approachZ, "APPROACH:" + e.id());
                    String joinNode = g.createExplicitNode("op_join:" + e.id(), op.roadJoinX, by, op.roadJoinZ, "ROADJOIN:" + e.id());
                    double dAJ = Math.max(1.0, Math.hypot(op.roadJoinX - op.approachX, op.roadJoinZ - op.approachZ));
                    g.addUndirectedEdge("pulloff_aj_" + e.id(), appNode, joinNode, Math.max(1, e.tier()), 5, dAJ, false,
                            List.of(new double[]{op.approachX, by, op.approachZ}, new double[]{op.roadJoinX, by, op.roadJoinZ}));
                    double midX = 0.5 * (op.roadJoinX + bx);
                    double midZ = 0.5 * (op.roadJoinZ + bz);
                    double dJB = Math.max(1.0, Math.hypot(bx - op.roadJoinX, bz - op.roadJoinZ));
                    g.addUndirectedEdge("pulloff_jb_" + e.id(), joinNode, bayNode, Math.max(1, e.tier()), 5, dJB, false,
                            List.of(
                                    new double[]{op.roadJoinX, by, op.roadJoinZ},
                                    new double[]{midX, by, midZ},
                                    new double[]{bx, by, bz}
                            ));
                    tapPoints.add(new TapPoint("__outpost__", e.id(), true, true, op.approachX, by, op.approachZ));
                    tapPoints.add(new TapPoint("__outpost__", e.id(), true, true, op.roadJoinX, by, op.roadJoinZ));
                }
            }
        }

        // 3. Collect road & spur endpoints with route-prefix provenance (prevents self-splitting!)
        for (StructureRegistry.StructureEntry r : rawRoads) {
            boolean isSpur = r.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD;
            String prefix = routePrefix(r.id());
            List<int[]> cl = r.roadCenterline();
            int[] f = cl.get(0);
            int[] l = cl.get(cl.size() - 1);
            tapPoints.add(new TapPoint(prefix, r.id(), isSpur, false, f[0] + 0.5, f[1] + 1.0, f[2] + 0.5));
            tapPoints.add(new TapPoint(prefix, r.id(), isSpur, false, l[0] + 0.5, l[1] + 1.0, l[2] + 0.5));
        }

        // 4. Add edges, splitting ONLY at the SINGLE closest interior vertex for external junctions / spurs
        for (StructureRegistry.StructureEntry r : rawRoads) {
            boolean isSpur = r.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD;
            String rPrefix = routePrefix(r.id());
            List<double[]> poly = toDoublePoly(r.roadCenterline());
            if (poly.isEmpty()) continue;
            if (poly.size() == 1) {
                double[] p = poly.get(0);
                poly = List.of(p, new double[]{p[0] + 0.5, p[1], p[2] + 0.5});
            }

            Set<Integer> splitSet = new HashSet<>();
            splitSet.add(0);
            splitSet.add(poly.size() - 1);
            if (poly.size() >= 5) {
                for (TapPoint tap : tapPoints) {
                    if (r.id().equals(tap.sourceEntryId())) continue;
                    if (!tap.isSpur() && rPrefix.equals(tap.sourceRoutePrefix())) continue;
                    double tol = tap.isOutpostTap() ? OUTPOST_TAP_TOL_M : TAP_TOL_M;
                    int bestIdx = -1;
                    double bestDist = tol;
                    for (int i = 2; i <= poly.size() - 3; i++) {
                        double[] pt = poly.get(i);
                        double d = Math.hypot(pt[0] - tap.x(), pt[2] - tap.z());
                        if (d <= bestDist && Math.abs(pt[1] - tap.y()) <= 6.0) {
                            bestDist = d;
                            bestIdx = i;
                        }
                    }
                    if (bestIdx >= 2) {
                        splitSet.add(bestIdx);
                    }
                }
            }

            List<Integer> splitIndices = new ArrayList<>(splitSet);
            Collections.sort(splitIndices);

            int roadTier = Math.max(1, Math.min(5, r.tier()));
            int width = Math.max(3, r.roadWidth());
            for (int s = 0; s < splitIndices.size() - 1; s++) {
                int aIdx = splitIndices.get(s);
                int bIdx = splitIndices.get(s + 1);
                if (bIdx <= aIdx) continue;
                List<double[]> subPoly = new ArrayList<>(poly.subList(aIdx, bIdx + 1));
                double[] first = subPoly.get(0);
                double[] last = subPoly.get(subPoly.size() - 1);
                String nA = g.getOrCreateNode(first[0], first[1], first[2], isSpur ? "SPUR" : "ROAD");
                String nB = g.getOrCreateNode(last[0], last[1], last[2], isSpur ? "SPUR" : "ROAD");
                if (nA.equals(nB)) continue;
                String edgeKey = r.id() + (splitIndices.size() > 2 ? ("_p" + s) : "");
                double len = polylineLength(subPoly);
                g.addUndirectedEdge(edgeKey, nA, nB, roadTier, width, len, isSpur, subPoly);
            }
        }

        // 4b. Build persistent HQ internal road subgraph (isolated from exterior ROAD nodes except via HQ_GATE portals)
        if (!hqRoads.isEmpty()) {
            g.hasHqInternalRoads = true;
            List<List<double[]>> hqPolys = new ArrayList<>(hqRoads.size());
            List<Set<Integer>> hqSplits = new ArrayList<>(hqRoads.size());
            List<double[]> hqTapCoords = new ArrayList<>();

            if (logisticsStore != null) {
                var hq = logisticsStore.getHq();
                if (Math.abs(hq.dockBayX) > 1e-3 || Math.abs(hq.dockBayZ) > 1e-3) {
                    g.createExplicitNode("hq_dock", hq.dockBayX, hq.dockBayY, hq.dockBayZ, "HQ_DOCK");
                    hqTapCoords.add(new double[]{hq.dockBayX, hq.dockBayY, hq.dockBayZ});
                }
            }
            for (RoadNode n : g.nodes.values()) {
                if (n.kind().startsWith("HQ_GATE:")) {
                    hqTapCoords.add(new double[]{n.x(), n.y(), n.z()});
                }
            }

            for (StructureRegistry.StructureEntry hr : hqRoads) {
                List<double[]> poly = toDoublePoly(hr.roadCenterline());
                if (poly.size() == 1) {
                    double[] p = poly.get(0);
                    poly = List.of(p, new double[]{p[0] + 0.5, p[1], p[2] + 0.5});
                }
                hqPolys.add(poly);
                Set<Integer> sp = new HashSet<>();
                if (!poly.isEmpty()) {
                    sp.add(0);
                    sp.add(poly.size() - 1);
                    hqTapCoords.add(poly.get(0));
                    hqTapCoords.add(poly.get(poly.size() - 1));
                    for (double[] pt : poly) {
                        g.hqRoadCells2m.add(HqAStarPlanner.packGridCell(pt[0], pt[2]));
                    }
                }
                hqSplits.add(sp);
            }

            // Split HQ roads at endpoints, dock/gate taps, and pairwise crossings so every T-junction / crossing is a shared node
            for (int a = 0; a < hqPolys.size(); a++) {
                List<double[]> pa = hqPolys.get(a);
                if (pa.size() < 3) continue;
                for (double[] tap : hqTapCoords) {
                    int bestIdx = -1;
                    double bestD = 3.5;
                    for (int i = 1; i < pa.size() - 1; i++) {
                        double[] pt = pa.get(i);
                        double d = Math.hypot(pt[0] - tap[0], pt[2] - tap[2]);
                        if (d <= bestD) {
                            bestD = d;
                            bestIdx = i;
                        }
                    }
                    if (bestIdx > 0) {
                        hqSplits.get(a).add(bestIdx);
                    }
                }
                for (int b = a + 1; b < hqPolys.size(); b++) {
                    List<double[]> pb = hqPolys.get(b);
                    if (pb.size() < 2) continue;
                    double bestD = 3.0;
                    int bestIa = -1, bestIb = -1;
                    for (int ia = 0; ia < pa.size(); ia++) {
                        double[] p1 = pa.get(ia);
                        for (int ib = 0; ib < pb.size(); ib++) {
                            double[] p2 = pb.get(ib);
                            double d = Math.hypot(p1[0] - p2[0], p1[2] - p2[2]);
                            if (d <= bestD) {
                                bestD = d;
                                bestIa = ia;
                                bestIb = ib;
                            }
                        }
                    }
                    if (bestIa >= 0 && bestIb >= 0) {
                        hqSplits.get(a).add(bestIa);
                        hqSplits.get(b).add(bestIb);
                    }
                }
            }

            for (int rIdx = 0; rIdx < hqRoads.size(); rIdx++) {
                StructureRegistry.StructureEntry hr = hqRoads.get(rIdx);
                List<double[]> poly = hqPolys.get(rIdx);
                if (poly.size() < 2) continue;
                List<Integer> splitIndices = new ArrayList<>(hqSplits.get(rIdx));
                Collections.sort(splitIndices);
                int width = Math.max(3, hr.roadWidth());
                for (int s = 0; s < splitIndices.size() - 1; s++) {
                    int aIdx = splitIndices.get(s);
                    int bIdx = splitIndices.get(s + 1);
                    if (bIdx <= aIdx) continue;
                    List<double[]> subPoly = new ArrayList<>(poly.subList(aIdx, bIdx + 1));
                    double[] first = subPoly.get(0);
                    double[] last = subPoly.get(subPoly.size() - 1);
                    String nA = g.getOrCreateHqNode(first[0], first[1], first[2]);
                    String nB = g.getOrCreateHqNode(last[0], last[1], last[2]);
                    if (nA.equals(nB)) continue;
                    String edgeKey = hr.id() + (splitIndices.size() > 2 ? ("_p" + s) : "");
                    double len = polylineLength(subPoly);
                    g.addUndirectedEdge(edgeKey, nA, nB, 0, width, len, false, subPoly);
                }
            }

            // Connect hq_dock and each HQ_GATE node to closest interior HQ_ROAD node
            List<RoadNode> hqRoadNodes = new ArrayList<>();
            for (RoadNode n : g.nodes.values()) {
                if ("HQ_ROAD".equals(n.kind()) && !g.adj.getOrDefault(n.id(), List.of()).isEmpty()) {
                    hqRoadNodes.add(n);
                }
            }
            RoadNode dockNode = g.nodes.get("hq_dock");
            if (dockNode != null) {
                RoadNode bestHq = g.findClosestTypedNode(dockNode, hqRoadNodes, 24.0, keepouts, true);
                if (bestHq == null) {
                    bestHq = g.findClosestTypedNode(dockNode, hqRoadNodes, 24.0, List.of(), false);
                }
                if (bestHq != null && !g.hasDirectEdge(dockNode.id(), bestHq.id())) {
                    double d = Math.max(1.0, Math.hypot(bestHq.x() - dockNode.x(), bestHq.z() - dockNode.z()));
                    g.addUndirectedEdge("hq_portal_dock_" + bestHq.id(), dockNode.id(), bestHq.id(), 0, 5, d, false,
                            List.of(new double[]{dockNode.x(), dockNode.y(), dockNode.z()}, new double[]{bestHq.x(), bestHq.y(), bestHq.z()}));
                }
            }
            for (RoadNode portal : new ArrayList<>(g.nodes.values())) {
                if (!portal.kind().startsWith("HQ_GATE:")) continue;
                RoadNode bestHq = g.findClosestTypedNode(portal, hqRoadNodes, 24.0, List.of(), false);
                if (bestHq != null && !g.hasDirectEdge(portal.id(), bestHq.id())) {
                    double d = Math.max(1.0, Math.hypot(bestHq.x() - portal.x(), bestHq.z() - portal.z()));
                    g.addUndirectedEdge("hq_portal_" + portal.id() + "_" + bestHq.id(), portal.id(), bestHq.id(), 0, 5, d, false,
                            List.of(new double[]{portal.x(), portal.y(), portal.z()}, new double[]{bestHq.x(), bestHq.y(), bestHq.z()}));
                }
            }
        }

        // Snapshot all nodes after road edge insertion
        List<RoadNode> nodeList = new ArrayList<>(g.nodes.values());

        // 5. Intermediate-station bypasses:
        //    - Large 49x49 OUTPOST_FRIENDLY / OUTPOST_ENEMY: true circular ring arc at r = baseR + 4.0m (matches flat paved ring road!)
        //    - Smaller rectangular outposts / CITADEL_SHELL / POI: chamfered +6m perimeter bypass
        for (StructureRegistry.StructureEntry e : reg.all()) {
            boolean isOutpostEntry = e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    || e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY;
            boolean isCircularRingOutpost = isOutpostEntry
                    && (e.maxX() - e.minX()) >= 44 && (e.maxZ() - e.minZ()) >= 44;
            if (!isOutpostEntry
                    && e.kind() != StructureRegistry.StructureKind.CITADEL_SHELL
                    && e.kind() != StructureRegistry.StructureKind.POI) {
                continue;
            }
            List<RoadNode> near = new ArrayList<>();
            for (RoadNode n : nodeList) {
                boolean isThisJoin = isCircularRingOutpost && n.kind().equals("ROADJOIN:" + e.id());
                if (!"ROAD".equals(n.kind()) && !"SPUR".equals(n.kind()) && !isThisJoin) continue;
                if (n.x() >= e.minX() - 24.0 && n.x() <= e.maxX() + 24.0
                        && n.z() >= e.minZ() - 24.0 && n.z() <= e.maxZ() + 24.0) {
                    near.add(n);
                }
            }
            if (near.size() < 2) continue;
            double cx = (e.minX() + e.maxX()) * 0.5 + 0.5;
            double cz = (e.minZ() + e.maxZ()) * 0.5 + 0.5;
            near.sort(Comparator.comparingDouble(n -> Math.atan2(n.z() - cz, n.x() - cx)));

            double ringR = Math.max(e.maxX() - e.minX(), e.maxZ() - e.minZ()) * 0.5 + 4.0;
            double bx0 = e.minX() - 6.0;
            double bz0 = e.minZ() - 6.0;
            double bx1 = e.maxX() + 6.0;
            double bz1 = e.maxZ() + 6.0;
            double[][] corners = new double[][]{
                    {bx1, bz1}, {bx0, bz1}, {bx0, bz0}, {bx1, bz0}
            };
            double connectCheck = isCircularRingOutpost ? 55.0 : BYPASS_CONNECT_CHECK_M;

            for (int idx = 0; idx < near.size(); idx++) {
                RoadNode a = near.get(idx);
                RoadNode b = near.get((idx + 1) % near.size());
                if (a.id().equals(b.id()) || g.hasDirectEdge(a.id(), b.id())) continue;
                if (g.shortestLengthBetween(a.id(), b.id(), connectCheck) <= connectCheck) continue;

                double angA = Math.atan2(a.z() - cz, a.x() - cx);
                double angB = Math.atan2(b.z() - cz, b.x() - cx);
                double span = angB - angA;
                if (span <= 0.0) span += Math.PI * 2.0;

                List<double[]> poly;
                double midY = 0.5 * (a.y() + b.y());
                if (isCircularRingOutpost) {
                    poly = new ArrayList<>();
                    poly.add(new double[]{a.x(), a.y(), a.z()});
                    int steps = Math.max(1, (int) Math.ceil(span / Math.toRadians(22.5)));
                    for (int s = 1; s < steps; s++) {
                        double ang = angA + (span * s) / steps;
                        double py = a.y() + (b.y() - a.y()) * (s / (double) steps);
                        poly.add(new double[]{cx + Math.cos(ang) * ringR, py, cz + Math.sin(ang) * ringR});
                    }
                    poly.add(new double[]{b.x(), b.y(), b.z()});
                } else {
                    List<double[]> rawPoly = new ArrayList<>();
                    rawPoly.add(new double[]{a.x(), a.y(), a.z()});
                    List<double[]> midCorners = new ArrayList<>();
                    for (double[] c : corners) {
                        double angC = Math.atan2(c[1] - cz, c[0] - cx);
                        double rel = angC - angA;
                        if (rel <= 0.0) rel += Math.PI * 2.0;
                        if (rel > 0.05 && rel < span - 0.05) {
                            midCorners.add(new double[]{rel, c[0], c[1]});
                        }
                    }
                    midCorners.sort(Comparator.comparingDouble(arr -> arr[0]));
                    for (double[] mc : midCorners) {
                        rawPoly.add(new double[]{mc[1], midY, mc[2]});
                    }
                    rawPoly.add(new double[]{b.x(), b.y(), b.z()});
                    poly = chamferPolylineCorners(rawPoly, BYPASS_CHAMFER_M);
                }

                boolean hitsWall = false;
                for (int pi = 0; pi < poly.size() - 1; pi++) {
                    double[] p0 = poly.get(pi);
                    double[] p1 = poly.get(pi + 1);
                    if (segmentHitsAnyKeepout(p0[0], p0[2], p1[0], p1[2], keepouts)) {
                        hitsWall = true;
                        break;
                    }
                }
                if (hitsWall) continue;

                String bypassKey = "bypass_" + e.id() + "_" + idx;
                double len = polylineLength(poly);
                g.addUndirectedEdge(bypassKey, a.id(), b.id(), Math.max(1, e.tier()), 5, len, false, poly);
            }
        }

        // 5b. Connect explicit HQ_GATE and OUTPOST semantic nodes cleanly to nearest ROAD/SPUR node without crossing walls
        for (RoadNode portal : nodeList) {
            boolean isGate = portal.kind().startsWith("HQ_GATE:");
            boolean isApproach = portal.kind().startsWith("APPROACH:");
            boolean isRoadJoin = portal.kind().startsWith("ROADJOIN:");
            boolean isOutpostBay = portal.kind().startsWith("OUTPOST:");
            if (!isGate && !isApproach && !isRoadJoin && !isOutpostBay) continue;

            if (isGate) {
                boolean hasExtLink = false;
                for (RoadEdge existing : g.adj.getOrDefault(portal.id(), List.of())) {
                    if (!isHqInternalEdgeKey(existing.edgeKey())) {
                        hasExtLink = true;
                        break;
                    }
                }
                if (hasExtLink) continue;
                RoadNode best = g.findClosestRoadNodeClear(portal, nodeList, 28.0, 10.0, keepouts);
                if (best != null) {
                    double d = Math.max(1.0, Math.hypot(best.x() - portal.x(), best.z() - portal.z()));
                    g.addUndirectedEdge("portal_" + portal.id() + "_" + best.id(), portal.id(), best.id(), 1, 5, d, false,
                            List.of(new double[]{portal.x(), portal.y(), portal.z()}, new double[]{best.x(), best.y(), best.z()}));
                }
                continue;
            }

            if (isOutpostBay) {
                // Only link bay directly if this outpost has NO approach/roadJoin pulloff (e.g. synthetic unit tests)
                String suffix = portal.kind().substring("OUTPOST:".length());
                if (g.nodes.containsKey("op_app:" + suffix) || g.nodes.containsKey("op_join:" + suffix)) {
                    continue;
                }
                RoadNode best = g.findClosestRoadNodeClear(portal, nodeList, 36.0, 14.0, keepouts);
                if (best == null) {
                    best = g.findClosestRoadNodeClear(portal, nodeList, 64.0, 18.0, keepouts);
                }
                if (best != null && !g.hasDirectEdge(portal.id(), best.id())) {
                    double d = Math.max(1.0, Math.hypot(best.x() - portal.x(), best.z() - portal.z()));
                    g.addUndirectedEdge("portal_" + portal.id() + "_" + best.id(), portal.id(), best.id(), 1, 5, d, false,
                            List.of(new double[]{portal.x(), portal.y(), portal.z()}, new double[]{best.x(), best.y(), best.z()}));
                }
                continue;
            }

            if (isApproach) {
                String suffix = portal.kind().substring("APPROACH:".length());
                RoadNode joinNode = g.nodes.get("op_join:" + suffix);
                RoadNode bestApp = g.findClosestRoadNodeClear(portal, nodeList, 36.0, 14.0, keepouts);
                RoadNode bestJoin = joinNode != null ? g.findClosestRoadNodeClear(joinNode, nodeList, 36.0, 14.0, keepouts) : null;
                if (bestApp == null && bestJoin == null) {
                    bestApp = g.findClosestRoadNodeClear(portal, nodeList, 64.0, 18.0, keepouts);
                }
                if (bestApp != null && !g.hasDirectEdge(portal.id(), bestApp.id())) {
                    double d = Math.max(1.0, Math.hypot(bestApp.x() - portal.x(), bestApp.z() - portal.z()));
                    g.addUndirectedEdge("portal_" + portal.id() + "_" + bestApp.id(), portal.id(), bestApp.id(), 1, 5, d, false,
                            List.of(new double[]{portal.x(), portal.y(), portal.z()}, new double[]{bestApp.x(), bestApp.y(), bestApp.z()}));
                }
                if (joinNode != null && bestJoin != null && !g.hasDirectEdge(joinNode.id(), bestJoin.id())) {
                    double dApp = bestApp != null ? Math.hypot(bestApp.x() - portal.x(), bestApp.z() - portal.z()) : Double.MAX_VALUE;
                    double dJoin = Math.hypot(bestJoin.x() - joinNode.x(), bestJoin.z() - joinNode.z());
                    if (bestApp == null || dJoin + 1.5 < dApp) {
                        g.addUndirectedEdge("portal_" + joinNode.id() + "_" + bestJoin.id(), joinNode.id(), bestJoin.id(), 1, 5, Math.max(1.0, dJoin), false,
                                List.of(new double[]{joinNode.x(), joinNode.y(), joinNode.z()}, new double[]{bestJoin.x(), bestJoin.y(), bestJoin.z()}));
                    }
                }
            }
        }

        // 6. Mark road edges that currently have damaged ghosts from FieldConstructionStore
        if (fieldStore != null) {
            for (StructureRegistry.StructureEntry r : rawRoads) {
                if (!fieldStore.findGhostsNear(
                        (r.minX() + r.maxX()) / 2,
                        (r.minY() + r.maxY()) / 2,
                        (r.minZ() + r.maxZ()) / 2,
                        Math.max(12, Math.max(r.maxX() - r.minX(), r.maxZ() - r.minZ())),
                        64
                ).isEmpty()) {
                    for (FieldConstructionStore.DamagedGhostRecord dg : fieldStore.findGhostsNear(
                            (r.minX() + r.maxX()) / 2, (r.minY() + r.maxY()) / 2, (r.minZ() + r.maxZ()) / 2,
                            Math.max(12, Math.max(r.maxX() - r.minX(), r.maxZ() - r.minZ())), 64
                    )) {
                        if (r.id().equals(dg.structureId())) {
                            g.markStructureIdDamaged(r.id());
                            break;
                        }
                    }
                }
            }
        }

        return g;
    }

    private static String routePrefix(String id) {
        if (id == null) return "";
        int idx = id.lastIndexOf("_seg");
        if (idx > 0 && idx + 4 < id.length()) {
            boolean allDigits = true;
            for (int i = idx + 4; i < id.length(); i++) {
                if (!Character.isDigit(id.charAt(i))) {
                    allDigits = false;
                    break;
                }
            }
            if (allDigits) return id.substring(0, idx);
        }
        return id;
    }

    private static List<double[]> chamferPolylineCorners(List<double[]> raw, double chamferDist) {
        if (raw.size() <= 2) return raw;
        List<double[]> out = new ArrayList<>();
        out.add(raw.get(0));
        for (int i = 1; i < raw.size() - 1; i++) {
            double[] prev = raw.get(i - 1);
            double[] cur = raw.get(i);
            double[] next = raw.get(i + 1);
            double v1x = cur[0] - prev[0], v1z = cur[2] - prev[2];
            double v2x = next[0] - cur[0], v2z = next[2] - cur[2];
            double l1 = Math.hypot(v1x, v1z);
            double l2 = Math.hypot(v2x, v2z);
            if (l1 > 1.0 && l2 > 1.0) {
                double dot = (v1x * v2x + v1z * v2z) / (l1 * l2);
                if (dot < 0.7) { // sharper than ~45 deg -> chamfer
                    double c = Math.min(chamferDist, 0.35 * Math.min(l1, l2));
                    out.add(new double[]{cur[0] - (v1x / l1) * c, cur[1], cur[2] - (v1z / l1) * c});
                    out.add(new double[]{cur[0] + (v2x / l2) * c, cur[1], cur[2] + (v2z / l2) * c});
                    continue;
                }
            }
            out.add(cur);
        }
        out.add(raw.get(raw.size() - 1));
        return out;
    }

    private RoadNode findClosestRoadNodeClear(
            RoadNode portal, List<RoadNode> nodeList, double maxDist, double maxDy, List<int[]> keepouts
    ) {
        RoadNode best = null;
        double bestD = maxDist;
        for (RoadNode cand : nodeList) {
            if (cand.id().equals(portal.id())) continue;
            if (!"ROAD".equals(cand.kind()) && !"SPUR".equals(cand.kind())) continue;
            if (adj.getOrDefault(cand.id(), List.of()).isEmpty()) continue;
            if (Math.abs(cand.y() - portal.y()) > maxDy) continue;
            double d = Math.hypot(cand.x() - portal.x(), cand.z() - portal.z());
            if (d <= bestD && !segmentHitsAnyKeepout(portal.x(), portal.z(), cand.x(), cand.z(), keepouts)) {
                bestD = d;
                best = cand;
            }
        }
        return best;
    }

    private double shortestLengthBetween(String startId, String goalId, double limitMeters) {
        if (startId.equals(goalId)) return 0.0;
        Map<String, Double> dist = new HashMap<>();
        record QEntry(String id, double d) {}
        PriorityQueue<QEntry> pq = new PriorityQueue<>(Comparator.comparingDouble(QEntry::d));
        dist.put(startId, 0.0);
        pq.add(new QEntry(startId, 0.0));
        while (!pq.isEmpty()) {
            QEntry cur = pq.poll();
            if (cur.d() > limitMeters) return Double.MAX_VALUE;
            if (cur.d() > dist.getOrDefault(cur.id(), Double.MAX_VALUE)) continue;
            if (cur.id().equals(goalId)) return cur.d();
            for (RoadEdge e : adj.getOrDefault(cur.id(), List.of())) {
                if (e.edgeKey().startsWith("pulloff_")) continue;
                double nd = cur.d() + e.lengthMeters();
                if (nd <= limitMeters && nd < dist.getOrDefault(e.toNodeId(), Double.MAX_VALUE)) {
                    dist.put(e.toNodeId(), nd);
                    pq.add(new QEntry(e.toNodeId(), nd));
                }
            }
        }
        return Double.MAX_VALUE;
    }

    public void markStructureIdDamaged(String structureId) {
        if (structureId == null) return;
        for (String ek : edges.keySet()) {
            if (ek.equals(structureId) || ek.startsWith(structureId + "_p")) {
                damagedEdgeKeys.add(ek);
            }
        }
    }

    public void markEdgeDamaged(String edgeKey) {
        if (edgeKey != null && !edgeKey.isBlank()) {
            damagedEdgeKeys.add(edgeKey);
        }
    }

    public void clearEdgeDamaged(String edgeKey) {
        damagedEdgeKeys.remove(edgeKey);
    }

    public Set<String> damagedEdgeKeys() {
        return Collections.unmodifiableSet(damagedEdgeKeys);
    }

    public Map<String, RoadNode> nodes() {
        return Collections.unmodifiableMap(nodes);
    }

    public Map<String, RoadEdge> edges() {
        return Collections.unmodifiableMap(edges);
    }

    private String createExplicitNode(String explicitId, double x, double y, double z, String kind) {
        if (!nodes.containsKey(explicitId)) {
            nodes.put(explicitId, new RoadNode(explicitId, x, y, z, kind));
            adj.put(explicitId, new ArrayList<>());
        }
        return explicitId;
    }

    public boolean hasHqInternalRoads() {
        return hasHqInternalRoads;
    }

    public Set<Long> collectHqRoadCells2m() {
        return Collections.unmodifiableSet(hqRoadCells2m);
    }

    public static boolean isHqInternalEdgeKey(String edgeKey) {
        return edgeKey != null && (edgeKey.startsWith("hq_road:") || edgeKey.startsWith("hq_portal_"));
    }

    private RoadNode findClosestTypedNode(
            RoadNode origin, List<RoadNode> candidates, double maxDist, List<int[]> keepouts, boolean checkKeepout
    ) {
        RoadNode best = null;
        double bestD = maxDist;
        for (RoadNode cand : candidates) {
            if (cand.id().equals(origin.id())) continue;
            double d = Math.hypot(cand.x() - origin.x(), cand.z() - origin.z());
            if (d <= bestD && (!checkKeepout || !segmentHitsAnyKeepout(origin.x(), origin.z(), cand.x(), cand.z(), keepouts))) {
                bestD = d;
                best = cand;
            }
        }
        return best;
    }

    private String getOrCreateHqNode(double x, double y, double z) {
        String bestId = null;
        double bestDist = NODE_MERGE_TOL_M;
        for (RoadNode n : nodes.values()) {
            if (!"HQ_ROAD".equals(n.kind())) continue;
            double d = Math.hypot(n.x() - x, n.z() - z);
            if (d <= bestDist && Math.abs(n.y() - y) <= NODE_MERGE_Y_TOL_M) {
                bestDist = d;
                bestId = n.id();
            }
        }
        if (bestId != null) {
            return bestId;
        }
        String id = "hqn_" + nodes.size();
        nodes.put(id, new RoadNode(id, x, y, z, "HQ_ROAD"));
        adj.put(id, new ArrayList<>());
        return id;
    }

    private String getOrCreateNode(double x, double y, double z, String kind) {
        String bestId = null;
        double bestDist = NODE_MERGE_TOL_M;
        for (RoadNode n : nodes.values()) {
            // Only merge against ROAD / SPUR nodes — never swallow semantic HQ_GATE or OUTPOST nodes!
            if (!"ROAD".equals(n.kind()) && !"SPUR".equals(n.kind())) continue;
            double d = Math.hypot(n.x() - x, n.z() - z);
            if (d <= bestDist && Math.abs(n.y() - y) <= NODE_MERGE_Y_TOL_M) {
                bestDist = d;
                bestId = n.id();
            }
        }
        if (bestId != null) {
            return bestId;
        }
        String id = "n_" + nodes.size();
        nodes.put(id, new RoadNode(id, x, y, z, kind));
        adj.put(id, new ArrayList<>());
        return id;
    }

    private void addUndirectedEdge(
            String edgeKey, String a, String b, int tier, int width, double len, boolean isSpur, List<double[]> poly
    ) {
        RoadEdge fwd = new RoadEdge(edgeKey, a, b, tier, width, len, isSpur, List.copyOf(poly));
        List<double[]> revPoly = new ArrayList<>(poly);
        Collections.reverse(revPoly);
        RoadEdge rev = new RoadEdge(edgeKey, b, a, tier, width, len, isSpur, List.copyOf(revPoly));
        edges.put(edgeKey, fwd);
        adj.computeIfAbsent(a, k -> new ArrayList<>()).add(fwd);
        adj.computeIfAbsent(b, k -> new ArrayList<>()).add(rev);
    }

    private boolean hasDirectEdge(String a, String b) {
        for (RoadEdge e : adj.getOrDefault(a, List.of())) {
            if (e.toNodeId().equals(b)) return true;
        }
        return false;
    }

    public String findNearestNode(double x, double z, double maxDist) {
        return findNearestNodeAvoidingForward(x, Double.NaN, z, maxDist, null);
    }

    public String findNearestNode(double x, double refY, double z, double maxDist) {
        return findNearestNodeAvoidingForward(x, refY, z, maxDist, null);
    }

    /**
     * Resolves nearest connected road node while optionally avoiding nodes lying ahead beyond an obstruction.
     */
    public String findNearestNodeAvoidingForward(double x, double z, double maxDist, double[] aheadObstacleXZ) {
        return findNearestNodeAvoidingForward(x, Double.NaN, z, maxDist, aheadObstacleXZ);
    }

    public String findNearestNodeAvoidingForward(double x, double refY, double z, double maxDist, double[] aheadObstacleXZ) {
        String best = null;
        double bestScore = Double.MAX_VALUE;
        String fallback = null;
        double fallbackScore = Double.MAX_VALUE;
        boolean useY = Double.isFinite(refY);
        double obsDx = aheadObstacleXZ != null ? (aheadObstacleXZ[0] - x) : 0.0;
        double obsDz = aheadObstacleXZ != null ? (aheadObstacleXZ[1] - z) : 0.0;
        double obsDist = Math.hypot(obsDx, obsDz);

        for (RoadNode n : nodes.values()) {
            if ("HQ_ROAD".equals(n.kind()) || "HQ_DOCK".equals(n.kind())) continue;
            if (adj.getOrDefault(n.id(), List.of()).isEmpty()) continue;
            if (n.kind().startsWith("HQ_GATE:")) {
                boolean hasExt = false;
                for (RoadEdge re : adj.getOrDefault(n.id(), List.of())) {
                    if (!isHqInternalEdgeKey(re.edgeKey())) {
                        hasExt = true;
                        break;
                    }
                }
                if (!hasExt) continue;
            }
            double d = Math.hypot(n.x() - x, n.z() - z);
            if (d > maxDist) continue;
            double score = useY ? (d + Math.abs(n.y() - refY) * 2.5) : d;
            if (score < fallbackScore) {
                fallbackScore = score;
                fallback = n.id();
            }
            if (aheadObstacleXZ != null && obsDist > 0.5) {
                double ndx = n.x() - x;
                double ndz = n.z() - z;
                double dot = ndx * obsDx + ndz * obsDz;
                if (dot > 0.0 && d > obsDist - 2.0) {
                    continue; // Skip far-side node beyond the crater/wall
                }
            }
            if (score < bestScore) {
                bestScore = score;
                best = n.id();
            }
        }
        return best != null ? best : fallback;
    }

    public RouteResult findRoute(
            double startX, double startZ,
            double goalX, double goalZ,
            Set<String> extraBlockedEdges,
            LogisticsConfig cfg
    ) {
        return findRoute(startX, startZ, goalX, goalZ, extraBlockedEdges, cfg, 96.0, null);
    }

    public String findExplicitNodeNear(double x, double z, double tol, String kindPrefix) {
        return findExplicitNodeNear(x, Double.NaN, z, tol, kindPrefix);
    }

    public String findExplicitNodeNear(double x, double refY, double z, double tol, String kindPrefix) {
        String best = null;
        double bestD = tol;
        boolean useY = Double.isFinite(refY);
        for (RoadNode n : nodes.values()) {
            if (adj.getOrDefault(n.id(), List.of()).isEmpty()) continue;
            if (!n.kind().startsWith(kindPrefix)) continue;
            if (useY && Math.abs(n.y() - refY) > 6.0) continue;
            double d = Math.hypot(n.x() - x, n.z() - z);
            if (d <= bestD) {
                bestD = d;
                best = n.id();
            }
        }
        return best;
    }

    public RouteResult findRouteToOutpost(
            double startX, double startZ,
            String outpostId,
            Set<String> extraBlockedEdges,
            LogisticsConfig cfg,
            double maxStartSnapDist,
            double[] aheadObstacleXZ
    ) {
        return findRouteToOutpost(startX, Double.NaN, startZ, outpostId, extraBlockedEdges, cfg, maxStartSnapDist, aheadObstacleXZ);
    }

    public RouteResult findRouteToOutpost(
            double startX, double startY, double startZ,
            String outpostId,
            Set<String> extraBlockedEdges,
            LogisticsConfig cfg,
            double maxStartSnapDist,
            double[] aheadObstacleXZ
    ) {
        String goalNode = outpostId != null ? ("op_bay:" + outpostId) : null;
        if (goalNode == null || !nodes.containsKey(goalNode) || adj.getOrDefault(goalNode, List.of()).isEmpty()) {
            return new RouteResult(false, List.of(), List.of(), List.of(), Double.MAX_VALUE, "");
        }
        String startNode = findExplicitNodeNear(startX, startY, startZ, 3.0, "HQ_GATE:");
        if (startNode == null) {
            startNode = findExplicitNodeNear(startX, startY, startZ, 2.0, "OUTPOST:");
        }
        if (startNode == null) {
            startNode = findNearestNodeAvoidingForward(startX, startY, startZ, maxStartSnapDist, aheadObstacleXZ);
        }
        RoadNode sn = startNode != null ? nodes.get(startNode) : null;
        double startNodeDist = sn != null ? Math.hypot(sn.x() - startX, sn.z() - startZ) : Double.MAX_VALUE;
        boolean snVertMismatch = sn != null && Double.isFinite(startY) && Math.abs(sn.y() - startY) > 6.0;
        EdgeProjection startProj = (startNode == null || startNodeDist > 18.0 || snVertMismatch)
                ? findClosestExteriorEdgeProjection(startX, startZ, startY, Math.max(48.0, maxStartSnapDist), extraBlockedEdges)
                : null;
        boolean snVertAlignedProj = snVertMismatch && startProj != null && Math.abs(startProj.y() - startY) <= 6.0;
        double snScore = sn != null ? (startNodeDist + (Double.isFinite(startY) ? Math.abs(sn.y() - startY) * 2.5 : 0.0)) : Double.MAX_VALUE;
        double spScore = startProj != null ? (startProj.distMeters() + (Double.isFinite(startY) ? Math.abs(startProj.y() - startY) * 2.5 : 0.0)) : Double.MAX_VALUE;
        if (startProj != null && (startNode == null || (snVertAlignedProj ? spScore < snScore : spScore + 8.0 < snScore))) {
            RoadEdge e = startProj.edge();
            List<double[]> poly = e.polyline();
            int sSeg = startProj.segIdx();
            double spd = cfg != null ? cfg.convoySpeedForRoadTier(e.roadTier()) : 0.45;
            List<double[]> fwd = new ArrayList<>();
            fwd.add(new double[]{startProj.x(), startProj.y(), startProj.z(), e.roadTier()});
            for (int i = sSeg + 1; i < poly.size(); i++) {
                double[] pt = poly.get(i);
                appendDedupWaypoint(fwd, pt[0], pt[1], pt[2], e.roadTier());
            }
            List<double[]> rev = new ArrayList<>();
            rev.add(new double[]{startProj.x(), startProj.y(), startProj.z(), e.roadTier()});
            for (int i = Math.min(sSeg, poly.size() - 1); i >= 0; i--) {
                double[] pt = poly.get(i);
                appendDedupWaypoint(rev, pt[0], pt[1], pt[2], e.roadTier());
            }
            RouteResult bestRes = null;
            double bestCost = Double.MAX_VALUE;
            String[] exitNodes = {e.toNodeId(), e.fromNodeId()};
            List<List<double[]>> exitPolys = List.of(fwd, rev);
            for (int ci = 0; ci < 2; ci++) {
                RouteResult mid = findRouteBetweenNodes(exitNodes[ci], goalNode, extraBlockedEdges, cfg);
                if (!mid.reachable()) continue;
                double leadCost = polylineLength(exitPolys.get(ci)) / Math.max(0.15, spd) + startProj.distMeters() * 1.5;
                double total = leadCost + mid.totalCost();
                if (total < bestCost) {
                    bestCost = total;
                    List<double[]> wps = new ArrayList<>();
                    for (double[] p : exitPolys.get(ci)) appendDedupWaypoint(wps, p[0], p[1], p[2], p[3]);
                    for (double[] p : mid.waypoints()) appendDedupWaypoint(wps, p[0], p[1], p[2], p[3]);
                    List<String> keys = new ArrayList<>();
                    keys.add(e.edgeKey());
                    keys.addAll(mid.edgeKeys());
                    List<Integer> tiers = new ArrayList<>();
                    tiers.add(e.roadTier());
                    tiers.addAll(mid.edgeTiers());
                    bestRes = new RouteResult(true, wps, keys, tiers, total, mid.entryGateId());
                }
            }
            if (bestRes != null) return bestRes;
        }
        if (startNode == null) {
            return new RouteResult(false, List.of(), List.of(), List.of(), Double.MAX_VALUE, "");
        }
        RouteResult res = findRouteBetweenNodes(startNode, goalNode, extraBlockedEdges, cfg);
        if (!res.reachable()) return res;
        return new RouteResult(true, res.waypoints(), res.edgeKeys(), res.edgeTiers(), res.totalCost() + startNodeDist * 1.5, res.entryGateId());
    }

    public record EdgeProjection(RoadEdge edge, int segIdx, double t, double x, double y, double z, double distMeters) {}

    public EdgeProjection findClosestExteriorEdgeProjection(
            double x, double z, double maxDist, Set<String> extraBlockedEdges
    ) {
        return findClosestExteriorEdgeProjection(x, z, Double.NaN, maxDist, extraBlockedEdges);
    }

    public EdgeProjection findClosestExteriorEdgeProjection(
            double x, double z, double refY, double maxDist, Set<String> extraBlockedEdges
    ) {
        EdgeProjection best = null;
        double bestScore = Double.MAX_VALUE;
        boolean useY = Double.isFinite(refY);
        for (RoadEdge e : edges.values()) {
            if (isHqInternalEdgeKey(e.edgeKey())) continue;
            if (damagedEdgeKeys.contains(e.edgeKey())) continue;
            if (extraBlockedEdges != null && extraBlockedEdges.contains(e.edgeKey())) continue;
            List<double[]> poly = e.polyline();
            if (poly == null || poly.isEmpty()) continue;
            if (poly.size() == 1) {
                double[] pt = poly.get(0);
                double d = Math.hypot(x - pt[0], z - pt[2]);
                if (d <= maxDist) {
                    double score = useY ? (d + Math.abs(pt[1] - refY) * 2.5) : d;
                    if (score < bestScore) {
                        bestScore = score;
                        best = new EdgeProjection(e, 0, 0.0, pt[0], pt[1], pt[2], d);
                    }
                }
                continue;
            }
            for (int i = 0; i < poly.size() - 1; i++) {
                double[] a = poly.get(i);
                double[] b = poly.get(i + 1);
                double dx = b[0] - a[0];
                double dz = b[2] - a[2];
                double len2 = dx * dx + dz * dz;
                double t = len2 < 1e-6 ? 0.0 : Math.max(0.0, Math.min(1.0, ((x - a[0]) * dx + (z - a[2]) * dz) / len2));
                double px = a[0] + dx * t;
                double py = a[1] + (b[1] - a[1]) * t;
                double pz = a[2] + dz * t;
                double d = Math.hypot(x - px, z - pz);
                if (d <= maxDist) {
                    double score = useY ? (d + Math.abs(py - refY) * 2.5) : d;
                    if (score < bestScore) {
                        bestScore = score;
                        best = new EdgeProjection(e, i, t, px, py, pz, d);
                    }
                }
            }
        }
        return best;
    }

    public RouteResult findRoute(
            double startX, double startZ,
            double goalX, double goalZ,
            Set<String> extraBlockedEdges,
            LogisticsConfig cfg,
            double maxStartSnapDist,
            double[] aheadObstacleXZ
    ) {
        return findRoute(startX, Double.NaN, startZ, goalX, Double.NaN, goalZ, extraBlockedEdges, cfg, maxStartSnapDist, aheadObstacleXZ);
    }

    public RouteResult findRoute(
            double startX, double startY, double startZ,
            double goalX, double goalY, double goalZ,
            Set<String> extraBlockedEdges,
            LogisticsConfig cfg,
            double maxStartSnapDist,
            double[] aheadObstacleXZ
    ) {
        String startNode = findExplicitNodeNear(startX, startY, startZ, 3.0, "HQ_GATE:");
        if (startNode == null) {
            startNode = findExplicitNodeNear(startX, startY, startZ, 2.0, "OUTPOST:");
        }
        if (startNode == null) {
            startNode = findNearestNodeAvoidingForward(startX, startY, startZ, maxStartSnapDist, aheadObstacleXZ);
        }
        String goalNode = findExplicitNodeNear(goalX, goalY, goalZ, 2.0, "OUTPOST:");
        if (goalNode == null) {
            goalNode = findExplicitNodeNear(goalX, goalY, goalZ, 3.0, "HQ_GATE:");
        }
        if (goalNode == null) {
            goalNode = findNearestNode(goalX, goalY, goalZ, 96.0);
        }
        RoadNode sn = startNode != null ? nodes.get(startNode) : null;
        RoadNode gn = goalNode != null ? nodes.get(goalNode) : null;
        double startNodeDist = sn != null ? Math.hypot(sn.x() - startX, sn.z() - startZ) : Double.MAX_VALUE;
        double goalNodeDist = gn != null ? Math.hypot(gn.x() - goalX, gn.z() - goalZ) : Double.MAX_VALUE;
        boolean snVertMismatch = sn != null && Double.isFinite(startY) && Math.abs(sn.y() - startY) > 6.0;
        boolean gnVertMismatch = gn != null && Double.isFinite(goalY) && Math.abs(gn.y() - goalY) > 6.0;

        EdgeProjection startProj = (startNode == null || startNodeDist > 18.0 || snVertMismatch)
                ? findClosestExteriorEdgeProjection(startX, startZ, startY, Math.max(48.0, maxStartSnapDist), extraBlockedEdges)
                : null;
        boolean snVertAlignedProj = snVertMismatch && startProj != null && Math.abs(startProj.y() - startY) <= 6.0;
        double snScore = sn != null ? (startNodeDist + (Double.isFinite(startY) ? Math.abs(sn.y() - startY) * 2.5 : 0.0)) : Double.MAX_VALUE;
        double spScore = startProj != null ? (startProj.distMeters() + (Double.isFinite(startY) ? Math.abs(startProj.y() - startY) * 2.5 : 0.0)) : Double.MAX_VALUE;
        boolean useStartProj = startProj != null && (startNode == null || (snVertAlignedProj ? spScore < snScore : spScore + 8.0 < snScore));

        EdgeProjection goalProj = (goalNode == null || goalNodeDist > 18.0 || gnVertMismatch)
                ? findClosestExteriorEdgeProjection(goalX, goalZ, goalY, 96.0, extraBlockedEdges)
                : null;
        boolean gnVertAlignedProj = gnVertMismatch && goalProj != null && Math.abs(goalProj.y() - goalY) <= 6.0;
        double gnScore = gn != null ? (goalNodeDist + (Double.isFinite(goalY) ? Math.abs(gn.y() - goalY) * 2.5 : 0.0)) : Double.MAX_VALUE;
        double gpScore = goalProj != null ? (goalProj.distMeters() + (Double.isFinite(goalY) ? Math.abs(goalProj.y() - goalY) * 2.5 : 0.0)) : Double.MAX_VALUE;
        boolean useGoalProj = goalProj != null && (goalNode == null || (gnVertAlignedProj ? gpScore < gnScore : gpScore + 8.0 < gnScore));

        if (!useStartProj && !useGoalProj) {
            if (startNode == null || goalNode == null) {
                return new RouteResult(false, List.of(), List.of(), List.of(), Double.MAX_VALUE, "");
            }
            double snapPenalty = startNodeDist + goalNodeDist;
            RouteResult res = findRouteBetweenNodes(startNode, goalNode, extraBlockedEdges, cfg);
            if (!res.reachable()) return res;
            return new RouteResult(true, res.waypoints(), res.edgeKeys(), res.edgeTiers(), res.totalCost() + snapPenalty * 1.5, res.entryGateId());
        }

        // Same exterior edge fast path (exact 3D tunnel/highway centerline slice — zero overshoot/backtrack)
        if (useStartProj && useGoalProj && startProj.edge().edgeKey().equals(goalProj.edge().edgeKey())) {
            RoadEdge e = startProj.edge();
            List<double[]> poly = e.polyline();
            int sSeg = startProj.segIdx();
            int gSeg = goalProj.segIdx();
            List<double[]> wps = new ArrayList<>();
            wps.add(new double[]{startProj.x(), startProj.y(), startProj.z(), e.roadTier()});
            if (sSeg < gSeg) {
                for (int i = sSeg + 1; i <= gSeg && i < poly.size(); i++) {
                    double[] pt = poly.get(i);
                    appendDedupWaypoint(wps, pt[0], pt[1], pt[2], e.roadTier());
                }
            } else if (sSeg > gSeg) {
                for (int i = Math.min(sSeg, poly.size() - 1); i >= gSeg + 1; i--) {
                    double[] pt = poly.get(i);
                    appendDedupWaypoint(wps, pt[0], pt[1], pt[2], e.roadTier());
                }
            }
            appendDedupWaypoint(wps, goalProj.x(), goalProj.y(), goalProj.z(), e.roadTier());
            double spd = cfg != null ? cfg.convoySpeedForRoadTier(e.roadTier()) : 0.45;
            double len = polylineLength(wps);
            double totalCost = len / Math.max(0.15, spd) + (startProj.distMeters() + goalProj.distMeters()) * 1.5;
            return new RouteResult(true, wps, List.of(e.edgeKey()), List.of(e.roadTier()), totalCost, "");
        }

        record StitchLeg(String nodeId, List<double[]> waypoints, List<String> edgeKeys, List<Integer> edgeTiers, double cost) {}
        List<StitchLeg> startCands = new ArrayList<>(2);
        if (useStartProj) {
            RoadEdge e = startProj.edge();
            List<double[]> poly = e.polyline();
            int sSeg = startProj.segIdx();
            double spd = cfg != null ? cfg.convoySpeedForRoadTier(e.roadTier()) : 0.45;
            // Exit toward toNodeId: startProj -> poly[sSeg+1 .. end]
            List<double[]> fwd = new ArrayList<>();
            fwd.add(new double[]{startProj.x(), startProj.y(), startProj.z(), e.roadTier()});
            for (int i = sSeg + 1; i < poly.size(); i++) {
                double[] pt = poly.get(i);
                appendDedupWaypoint(fwd, pt[0], pt[1], pt[2], e.roadTier());
            }
            startCands.add(new StitchLeg(e.toNodeId(), fwd, List.of(e.edgeKey()), List.of(e.roadTier()),
                    polylineLength(fwd) / Math.max(0.15, spd) + startProj.distMeters() * 1.5));
            // Exit toward fromNodeId: startProj -> poly[sSeg .. 0]
            List<double[]> rev = new ArrayList<>();
            rev.add(new double[]{startProj.x(), startProj.y(), startProj.z(), e.roadTier()});
            for (int i = Math.min(sSeg, poly.size() - 1); i >= 0; i--) {
                double[] pt = poly.get(i);
                appendDedupWaypoint(rev, pt[0], pt[1], pt[2], e.roadTier());
            }
            startCands.add(new StitchLeg(e.fromNodeId(), rev, List.of(e.edgeKey()), List.of(e.roadTier()),
                    polylineLength(rev) / Math.max(0.15, spd) + startProj.distMeters() * 1.5));
        } else if (startNode != null) {
            startCands.add(new StitchLeg(startNode, List.of(), List.of(), List.of(), startNodeDist * 1.5));
        }

        List<StitchLeg> goalCands = new ArrayList<>(2);
        if (useGoalProj) {
            RoadEdge e = goalProj.edge();
            List<double[]> poly = e.polyline();
            int gSeg = goalProj.segIdx();
            double spd = cfg != null ? cfg.convoySpeedForRoadTier(e.roadTier()) : 0.45;
            // Enter from fromNodeId: poly[0 .. gSeg] -> goalProj
            List<double[]> fwd = new ArrayList<>();
            for (int i = 0; i <= Math.min(gSeg, poly.size() - 1); i++) {
                double[] pt = poly.get(i);
                appendDedupWaypoint(fwd, pt[0], pt[1], pt[2], e.roadTier());
            }
            appendDedupWaypoint(fwd, goalProj.x(), goalProj.y(), goalProj.z(), e.roadTier());
            goalCands.add(new StitchLeg(e.fromNodeId(), fwd, List.of(e.edgeKey()), List.of(e.roadTier()),
                    polylineLength(fwd) / Math.max(0.15, spd) + goalProj.distMeters() * 1.5));
            // Enter from toNodeId: poly[end .. gSeg+1] -> goalProj
            List<double[]> rev = new ArrayList<>();
            for (int i = poly.size() - 1; i >= gSeg + 1; i--) {
                double[] pt = poly.get(i);
                appendDedupWaypoint(rev, pt[0], pt[1], pt[2], e.roadTier());
            }
            appendDedupWaypoint(rev, goalProj.x(), goalProj.y(), goalProj.z(), e.roadTier());
            goalCands.add(new StitchLeg(e.toNodeId(), rev, List.of(e.edgeKey()), List.of(e.roadTier()),
                    polylineLength(rev) / Math.max(0.15, spd) + goalProj.distMeters() * 1.5));
        } else if (goalNode != null) {
            goalCands.add(new StitchLeg(goalNode, List.of(), List.of(), List.of(), goalNodeDist * 1.5));
        }

        double bestCost = Double.MAX_VALUE;
        RouteResult bestRes = null;
        for (StitchLeg sc : startCands) {
            for (StitchLeg gc : goalCands) {
                RouteResult mid = findRouteBetweenNodes(sc.nodeId(), gc.nodeId(), extraBlockedEdges, cfg);
                if (!mid.reachable()) continue;
                double total = sc.cost() + mid.totalCost() + gc.cost();
                if (total < bestCost) {
                    bestCost = total;
                    List<double[]> wps = new ArrayList<>();
                    for (double[] p : sc.waypoints()) appendDedupWaypoint(wps, p[0], p[1], p[2], p[3]);
                    for (double[] p : mid.waypoints()) appendDedupWaypoint(wps, p[0], p[1], p[2], p[3]);
                    for (double[] p : gc.waypoints()) appendDedupWaypoint(wps, p[0], p[1], p[2], p[3]);
                    List<String> keys = new ArrayList<>(sc.edgeKeys());
                    keys.addAll(mid.edgeKeys());
                    keys.addAll(gc.edgeKeys());
                    List<Integer> tiers = new ArrayList<>(sc.edgeTiers());
                    tiers.addAll(mid.edgeTiers());
                    tiers.addAll(gc.edgeTiers());
                    bestRes = new RouteResult(true, wps, keys, tiers, total, mid.entryGateId());
                }
            }
        }
        return bestRes != null ? bestRes : new RouteResult(false, List.of(), List.of(), List.of(), Double.MAX_VALUE, "");
    }

    private static void appendDedupWaypoint(List<double[]> list, double x, double y, double z, double tier) {
        if (!list.isEmpty()) {
            double[] prev = list.get(list.size() - 1);
            if (Math.hypot(prev[0] - x, prev[2] - z) < 1.0) return;
        }
        list.add(new double[]{x, y, z, tier});
    }

    public String findNearestHqNode(double x, double z, double maxDist) {
        return findNearestHqNodeAvoidingForward(x, z, maxDist, null);
    }

    public String findNearestHqNodeAvoidingForward(double x, double z, double maxDist, double[] aheadObstacleXZ) {
        String best = null;
        double bestD = maxDist;
        String fallback = null;
        double fallbackD = maxDist;
        double obsDx = aheadObstacleXZ != null ? (aheadObstacleXZ[0] - x) : 0.0;
        double obsDz = aheadObstacleXZ != null ? (aheadObstacleXZ[1] - z) : 0.0;
        double obsDist = Math.hypot(obsDx, obsDz);

        for (RoadNode n : nodes.values()) {
            if (!"HQ_ROAD".equals(n.kind()) && !"HQ_DOCK".equals(n.kind()) && !n.kind().startsWith("HQ_GATE:")) continue;
            boolean hasHqEdge = false;
            for (RoadEdge re : adj.getOrDefault(n.id(), List.of())) {
                if (isHqInternalEdgeKey(re.edgeKey())) {
                    hasHqEdge = true;
                    break;
                }
            }
            if (!hasHqEdge) continue;
            double d = Math.hypot(n.x() - x, n.z() - z);
            if (d <= fallbackD) {
                fallbackD = d;
                fallback = n.id();
            }
            if (aheadObstacleXZ != null && obsDist > 0.5) {
                double ndx = n.x() - x;
                double ndz = n.z() - z;
                double dot = ndx * obsDx + ndz * obsDz;
                if (dot > 0.0 && d > obsDist - 2.0) {
                    continue; // Skip far-side HQ node beyond the barrier/obstacle
                }
            }
            if (d <= bestD) {
                bestD = d;
                best = n.id();
            }
        }
        return best != null ? best : fallback;
    }

    public RouteResult findHqInternalRoute(
            double startX, double startZ,
            double goalX, double goalZ,
            Set<String> extraBlockedEdges,
            LogisticsConfig cfg
    ) {
        return findHqInternalRoute(startX, startZ, goalX, goalZ, extraBlockedEdges, cfg, null);
    }

    public RouteResult findHqInternalRoute(
            double startX, double startZ,
            double goalX, double goalZ,
            Set<String> extraBlockedEdges,
            LogisticsConfig cfg,
            double[] aheadObstacleXZ
    ) {
        if (!hasHqInternalRoads) {
            return new RouteResult(false, List.of(), List.of(), List.of(), Double.MAX_VALUE, "");
        }
        String startNode = findExplicitNodeNear(startX, startZ, 3.5, "HQ_DOCK");
        if (startNode == null) startNode = findExplicitNodeNear(startX, startZ, 4.0, "HQ_GATE:");
        if (startNode == null) startNode = findNearestHqNodeAvoidingForward(startX, startZ, 28.0, aheadObstacleXZ);

        String goalNode = findExplicitNodeNear(goalX, goalZ, 3.5, "HQ_DOCK");
        if (goalNode == null) goalNode = findExplicitNodeNear(goalX, goalZ, 4.0, "HQ_GATE:");
        if (goalNode == null) goalNode = findNearestHqNode(goalX, goalZ, 28.0);

        if (startNode == null || goalNode == null) {
            return new RouteResult(false, List.of(), List.of(), List.of(), Double.MAX_VALUE, "");
        }
        RoadNode sn = nodes.get(startNode);
        RoadNode gn = nodes.get(goalNode);
        double snapPenalty = (sn != null ? Math.hypot(sn.x() - startX, sn.z() - startZ) : 0.0)
                + (gn != null ? Math.hypot(gn.x() - goalX, gn.z() - goalZ) : 0.0);
        RouteResult res = findRouteBetweenNodesInternal(startNode, goalNode, extraBlockedEdges, cfg, true, false);
        if (!res.reachable()) return res;
        return new RouteResult(true, res.waypoints(), res.edgeKeys(), res.edgeTiers(), res.totalCost() + snapPenalty * 1.5, res.entryGateId());
    }

    public RouteResult findRouteBetweenNodes(
            String startNode,
            String goalNode,
            Set<String> extraBlockedEdges,
            LogisticsConfig cfg
    ) {
        return findRouteBetweenNodesInternal(startNode, goalNode, extraBlockedEdges, cfg, false, true);
    }

    private RouteResult findRouteBetweenNodesInternal(
            String startNode,
            String goalNode,
            Set<String> extraBlockedEdges,
            LogisticsConfig cfg,
            boolean hqOnly,
            boolean exteriorOnly
    ) {
        if (startNode == null || goalNode == null || !nodes.containsKey(startNode) || !nodes.containsKey(goalNode)) {
            return new RouteResult(false, List.of(), List.of(), List.of(), Double.MAX_VALUE, "");
        }
        if (startNode.equals(goalNode)) {
            RoadNode n = nodes.get(startNode);
            return new RouteResult(true, List.of(new double[]{n.x(), n.y(), n.z(), hqOnly ? 0.0 : 1.0}), List.of(), List.of(), 0.0, "");
        }

        Map<String, Double> dist = new HashMap<>();
        Map<String, RoadEdge> prevEdge = new HashMap<>();
        Map<String, String> prevNode = new HashMap<>();
        record QEntry(String id, double d) {}
        PriorityQueue<QEntry> pq = new PriorityQueue<>(Comparator.comparingDouble(QEntry::d));

        dist.put(startNode, 0.0);
        pq.add(new QEntry(startNode, 0.0));

        while (!pq.isEmpty()) {
            QEntry cur = pq.poll();
            if (cur.d() > dist.getOrDefault(cur.id(), Double.MAX_VALUE)) continue;
            if (cur.id().equals(goalNode)) break;

            for (RoadEdge e : adj.getOrDefault(cur.id(), List.of())) {
                boolean isHqEdge = isHqInternalEdgeKey(e.edgeKey());
                if (hqOnly && !isHqEdge) continue;
                if (exteriorOnly && isHqEdge) continue;
                if (damagedEdgeKeys.contains(e.edgeKey())) continue;
                if (extraBlockedEdges != null && extraBlockedEdges.contains(e.edgeKey())) continue;
                double spd;
                if (isHqEdge) {
                    spd = cfg != null ? cfg.convoyHqSpeed() : 0.35;
                } else {
                    spd = cfg != null ? cfg.convoySpeedForRoadTier(e.roadTier()) : 0.45;
                }
                double cost = e.lengthMeters() / Math.max(0.15, spd);
                if (e.edgeKey().startsWith("bypass_")) {
                    cost *= BYPASS_COST_MULT;
                }
                double nd = cur.d() + cost;
                if (nd < dist.getOrDefault(e.toNodeId(), Double.MAX_VALUE)) {
                    dist.put(e.toNodeId(), nd);
                    prevEdge.put(e.toNodeId(), e);
                    prevNode.put(e.toNodeId(), cur.id());
                    pq.add(new QEntry(e.toNodeId(), nd));
                }
            }
        }

        if (!dist.containsKey(goalNode)) {
            return new RouteResult(false, List.of(), List.of(), List.of(), Double.MAX_VALUE, "");
        }

        List<RoadEdge> chain = new ArrayList<>();
        String cur = goalNode;
        while (!cur.equals(startNode)) {
            RoadEdge pe = prevEdge.get(cur);
            if (pe == null) break;
            chain.add(pe);
            cur = prevNode.get(cur);
        }
        Collections.reverse(chain);

        List<double[]> waypoints = new ArrayList<>();
        List<String> edgeKeys = new ArrayList<>();
        List<Integer> edgeTiers = new ArrayList<>();
        for (RoadEdge e : chain) {
            edgeKeys.add(e.edgeKey());
            edgeTiers.add(e.roadTier());
            for (int i = 0; i < e.polyline().size(); i++) {
                double[] pt = e.polyline().get(i);
                if (!waypoints.isEmpty()) {
                    double[] prev = waypoints.get(waypoints.size() - 1);
                    if (Math.hypot(prev[0] - pt[0], prev[2] - pt[2]) < 1.5) continue;
                }
                waypoints.add(new double[]{pt[0], pt[1], pt[2], e.roadTier()});
            }
        }
        return new RouteResult(true, waypoints, edgeKeys, edgeTiers, dist.get(goalNode), "");
    }

    /**
     * Resolves the closest road edge key & tier to a world XZ coordinate.
     */
    public RoadEdge findClosestEdge(double x, double z, double maxPerpDist) {
        return findClosestEdgeFiltered(x, z, maxPerpDist, false);
    }

    public RoadEdge findClosestHqEdge(double x, double z, double maxPerpDist) {
        return findClosestEdgeFiltered(x, z, maxPerpDist, true);
    }

    private RoadEdge findClosestEdgeFiltered(double x, double z, double maxPerpDist, boolean hqOnly) {
        RoadEdge best = null;
        double bestDist = maxPerpDist;
        for (RoadEdge e : edges.values()) {
            if (hqOnly && !isHqInternalEdgeKey(e.edgeKey())) continue;
            List<double[]> poly = e.polyline();
            for (int i = 0; i < poly.size() - 1; i++) {
                double[] a = poly.get(i);
                double[] b = poly.get(i + 1);
                double[] cp = FrontlineCorridorLogic.closestPointOnSegmentXZ(x, z, a[0], a[2], b[0], b[2]);
                double d = Math.hypot(x - cp[0], z - cp[1]);
                if (d <= bestDist) {
                    bestDist = d;
                    best = e;
                }
            }
        }
        return best;
    }

    private static List<double[]> toDoublePoly(List<int[]> raw) {
        List<double[]> out = new ArrayList<>(raw.size());
        for (int[] pt : raw) {
            if (pt.length >= 3) {
                // RoadCenterline stores deckY (top solid block); vehicles drive at deckY + 1.0 (drivable air above surface)
                out.add(new double[]{pt[0] + 0.5, pt[1] + 1.0, pt[2] + 0.5});
            }
        }
        return out;
    }

    private static double polylineLength(List<double[]> poly) {
        double sum = 0.0;
        for (int i = 0; i < poly.size() - 1; i++) {
            double[] a = poly.get(i);
            double[] b = poly.get(i + 1);
            sum += Math.hypot(b[0] - a[0], b[2] - a[2]);
        }
        return Math.max(1.0, sum);
    }

    public static boolean segmentHitsAnyKeepout(double ax, double az, double bx, double bz, List<int[]> keepouts) {
        if (keepouts == null || keepouts.isEmpty()) return false;
        for (int[] k : keepouts) {
            if (k.length < 4) continue;
            if (segmentIntersectsAabb(ax, az, bx, bz, k[0], k[1], k[2], k[3])) {
                return true;
            }
        }
        return false;
    }

    private static boolean segmentIntersectsAabb(
            double x0, double z0, double x1, double z1,
            double minX, double minZ, double maxX, double maxZ
    ) {
        double t0 = 0.0;
        double t1 = 1.0;
        double dx = x1 - x0;
        double dz = z1 - z0;
        double[] p = {-dx, dx, -dz, dz};
        double[] q = {x0 - minX, maxX - x0, z0 - minZ, maxZ - z0};
        for (int i = 0; i < 4; i++) {
            if (Math.abs(p[i]) < 1e-9) {
                if (q[i] < 0.0) return false;
            } else {
                double r = q[i] / p[i];
                if (p[i] < 0.0) {
                    if (r > t1) return false;
                    if (r > t0) t0 = r;
                } else {
                    if (r < t0) return false;
                    if (r < t1) t1 = r;
                }
            }
        }
        return t0 <= t1;
    }
}
