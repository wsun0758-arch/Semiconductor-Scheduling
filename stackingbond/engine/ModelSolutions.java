package com.pxsemi.fso.algorithm.scheduling.stackingbond.engine;

import com.google.ortools.linearsolver.MPVariable;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.common.StackingBondStatusEnum;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.engine.mip.ModelIndex;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.engine.mip.ModelVariables;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.entity.StackingBondDayLoadRow;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.entity.StackingBondBindRow;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.*;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.util.ModelUtils;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.util.*;

/**
 * Stacking Bond 解解释（对应 Litho ModelSolutions）：
 * X/Y 变量值回写分配结果，直接生成两张 UI 展示表行形状的结果 DTO
 * （StackingBondDayLoadRow = UI_STACKING_BOND_DAY_LOAD 行：每 (机台, 等值负载段) 一行；
 *   StackingBondBindRow = UI_STACKING_BOND_BIND_DETAIL 行：每 (段, 机台) 一行），
 * 落库侧（StackingBondUiTableWriter）仅补 schedulingTime/stage/step/审计字段，不再做转换。
 *
 * <p>状态规则：group 按输入顺序（工艺顺序）——已绑机台的 group=bound；
 * 第一个未绑 group=decision（接入 Litho runpath 的唯一来源）；其余未绑=pending；
 * free layer=free。</p>
 */
@Slf4j
public class ModelSolutions {

    private final StackingBondObjectLoader objectLoader;
    private final ModelVariables vars;
    private final ModelIndex indexSet;

    /**
     * 构造解解释器。
     *
     * @param objectLoader 入参装载器（结果行写入其容器）
     * @param vars         建模变量集（X/Y/L 变量定位，变量解值经 var.solutionValue() 读取）
     * @param indexSet     建模索引（机台集/天数，用于统计）
     */
    public ModelSolutions(StackingBondObjectLoader objectLoader,
                          ModelVariables vars, ModelIndex indexSet) {
        this.objectLoader = objectLoader;
        this.vars = vars;
        this.indexSet = indexSet;
    }

    /**
     * 解解释总入口：分配回写 → 生成绑定明细行（buildBondRows）→ 生成负载矩阵行（buildLoadRows）→ 统计日志。
     * 绑定明细行写入 objectLoader.resultBondRows，负载矩阵行写入 objectLoader.resultLoadRows。
     */
    public void interpretSolutions() {
        this.interpretAssignments();
        this.buildBondRows();
        this.buildLoadRows();
        this.logSolutionStats();
    }

    /** X/Y → assignedEqp 回写 */
    private void interpretAssignments() {
        for (StackingBondGroupKey key : objectLoader.groups) {
            for (String eqp : objectLoader.groupCandidates.get(key)) {
                MPVariable x = vars.xVars.get(
                        ModelUtils.varNameFormat(List.of(key.lotId(), key.groupId(), eqp)));
                if (x != null && solutionValue(x) > 0.5) {
                    objectLoader.assignedEqpByGroup.put(key, eqp);
                    break;
                }
            }
        }
        for (StackingBondFreeLayerKey key : objectLoader.freeLayers) {
            for (String eqp : objectLoader.freeLayerCandidates.get(key)) {
                MPVariable y = vars.yVars.get(
                        ModelUtils.varNameFormat(List.of(key.lotId(), key.layerId(), eqp)));
                if (y != null && solutionValue(y) > 0.5) {
                    objectLoader.assignedEqpByFreeLayer.put(key, eqp);
                    break;
                }
            }
        }
    }

    /** 每个 lot 的 group 状态：第一个未绑 group=本次决策，其余未绑=待决策 */
    private Map<StackingBondGroupKey, String> groupStatusMap() {
        Map<String, Boolean> decided = new HashMap<>();
        Map<StackingBondGroupKey, String> statusMap = new LinkedHashMap<>();
        for (StackingBondGroupKey key : objectLoader.groups) {
            StackingBondGroupInput group = objectLoader.groupInputs.get(key);
            if (group.getBoundEqp() != null && !group.getBoundEqp().isEmpty()) {
                statusMap.put(key, StackingBondStatusEnum.BOUND);
                continue;
            }
            if (Boolean.TRUE.equals(decided.get(key.lotId()))) {
                statusMap.put(key, StackingBondStatusEnum.PENDING);
            } else {
                statusMap.put(key, StackingBondStatusEnum.DECIDED);
                decided.put(key.lotId(), Boolean.TRUE);
            }
        }
        return statusMap;
    }

    /**
     * 结果行②（StackingBondDayLoadRow = UI_STACKING_BOND_DAY_LOAD 行）：
     * 每 (机台, 等值负载段) 一行。按 (机台, 天) 汇总各段分项负载（跨 lot 聚合），
     * 相邻天构成完全一致且无新段起始的天合并为一行；HAS_NEW_SEGMENT=1 标段首（新段起始天）。
     */
    private void buildBondRows() {
        // (机台, 天) → 分项构成 [bound, decision, pending, free]
        Map<String, TreeMap<LocalDateTime, int[]>> eqpDayLoads = new LinkedHashMap<>();
        // 段首天：每个段在其机台上的最早负载天（同机台可多段）
        Map<String, Set<LocalDateTime>> segmentStartDays = new LinkedHashMap<>();
        Map<StackingBondGroupKey, String> statusMap = groupStatusMap();
        for (StackingBondGroupKey key : objectLoader.groups) {
            accumulateDayLoad(eqpDayLoads, segmentStartDays,
                    objectLoader.assignedEqpByGroup.get(key),
                    statusMap.get(key), objectLoader.groupDayWafer.get(key));
        }
        for (StackingBondFreeLayerKey key : objectLoader.freeLayers) {
            accumulateDayLoad(eqpDayLoads, segmentStartDays,
                    objectLoader.assignedEqpByFreeLayer.get(key),
                    StackingBondStatusEnum.FREE_LAYER, objectLoader.freeLayerDayWafer.get(key));
        }
        for (Map.Entry<String, TreeMap<LocalDateTime, int[]>> eqpEntry : eqpDayLoads.entrySet()) {
            mergeAndFlushDayLoads(eqpEntry.getKey(), eqpEntry.getValue(),
                    segmentStartDays.getOrDefault(eqpEntry.getKey(), Set.of()));
        }
        objectLoader.resultLoadRows.sort(Comparator.comparing(StackingBondDayLoadRow::getEqpId)
                .thenComparing(StackingBondDayLoadRow::getStartTime));
    }

    /** 单段逐天负载累入 (机台, 天) 聚合表：状态定分项列，段最早天记入段首天集合 */
    private void accumulateDayLoad(Map<String, TreeMap<LocalDateTime, int[]>> eqpDayLoads,
                                   Map<String, Set<LocalDateTime>> segmentStartDays,
                                   String eqp, String statusCn, Map<Integer, Integer> dayWafer) {
        if (eqp == null || eqp.isEmpty() || dayWafer == null || dayWafer.isEmpty()) {
            return;
        }
        int col = columnIndex(statusCn);
        if (col < 0) {
            return;
        }
        TreeMap<LocalDateTime, int[]> dayMap = eqpDayLoads.computeIfAbsent(eqp, k -> new TreeMap<>());
        LocalDateTime firstDay = null;
        for (Map.Entry<Integer, Integer> e : dayWafer.entrySet()) {
            LocalDateTime day = anchorDate().plusDays(e.getKey());
            if (firstDay == null || day.isBefore(firstDay)) {
                firstDay = day;
            }
            int[] loads = dayMap.computeIfAbsent(day, k -> new int[4]);
            loads[col] += e.getValue() == null ? 0 : e.getValue();
        }
        if (firstDay != null) {
            segmentStartDays.computeIfAbsent(eqp, k -> new LinkedHashSet<>()).add(firstDay);
        }
    }

    /** 相邻天构成一致且无新段起始的合并为等值段，逐段落行 */
    private void mergeAndFlushDayLoads(String eqp, TreeMap<LocalDateTime, int[]> dayMap,
                                       Set<LocalDateTime> startDays) {
        LocalDateTime runStart = null;
        LocalDateTime runEnd = null;
        int[] runLoads = null;
        boolean runHasNewSeg = false;
        LocalDateTime prevDay = null;
        for (Map.Entry<LocalDateTime, int[]> dayEntry : dayMap.entrySet()) {
            LocalDateTime day = dayEntry.getKey();
            int[] loads = dayEntry.getValue();
            boolean newSegDay = startDays.contains(day);
            boolean merge = runLoads != null && prevDay != null
                    && prevDay.plusDays(1).equals(day)
                    && !newSegDay
                    && Arrays.equals(runLoads, loads);
            if (merge) {
                runEnd = day;
            } else {
                flushDayLoadRow(eqp, runStart, runEnd, runLoads, runHasNewSeg);
                runStart = day;
                runEnd = day;
                runLoads = loads.clone();
                runHasNewSeg = newSegDay;
            }
            prevDay = day;
        }
        flushDayLoadRow(eqp, runStart, runEnd, runLoads, runHasNewSeg);
    }

    /** 组装单行负载段：分项构成 + TOTAL + 候选+Free 日均值 + 段首标记 */
    private void flushDayLoadRow(String eqpId, LocalDateTime runStart, LocalDateTime runEnd,
                                 int[] loads, boolean hasNewSeg) {
        if (runStart == null || runEnd == null || loads == null) {
            return;
        }
        int bound = loads[0];
        int decision = loads[1];
        int pending = loads[2];
        int free = loads[3];
        objectLoader.resultLoadRows.add(StackingBondDayLoadRow.builder()
                .modelVersion(objectLoader.input.getModelVersion())
                .eqpId(eqpId)
                .startTime(runStart)
                .endTime(runEnd)
                .boundLoad(bound)
                .decisionLoad(decision)
                .pendingLoad(pending)
                .freeLoad(free)
                .totalLoad(bound + decision + pending + free)
                .candidateFreeAvg((double) (pending + free))
                .hasNewSegment(hasNewSeg ? 1 : 0)
                .isEqpUnavailable(0)
                .build());
    }

    /**
     * 结果行①（StackingBondBindRow = UI_STACKING_BOND_BIND_DETAIL 行）：
     * 每 (段, 机台) 一行——bound/decision：主机台行 IS_PRIMARY=1（LOAD_PCS=段负载）
     * + 其余候选机台行 IS_CANDIDATE=1、LOAD_PCS=0；pending/free：投影机台行
     * IS_PRIMARY=0、IS_CANDIDATE=1（LOAD_PCS=段负载）+ 其余候选机台行。
     * startTime/endTime=段起止加工时间（段内最早/最晚负载天）；stage/step 由消息
     * lot 元数据在落库侧补全（引擎入参无此信息）。
     */
    private void buildLoadRows() {
        Map<StackingBondGroupKey, String> statusMap = groupStatusMap();
        for (StackingBondGroupKey key : objectLoader.groups) {
            StackingBondGroupInput group = objectLoader.groupInputs.get(key);
            StackingBondLotInput lot = objectLoader.lotOfGroup.get(key);
            Map<Integer, Integer> dayWafer = objectLoader.groupDayWafer.get(key);
            if (dayWafer == null || dayWafer.isEmpty()) {
                continue;
            }
            boolean boundOrDecision = StackingBondStatusEnum.BOUND.equals(statusMap.get(key))
                    || StackingBondStatusEnum.DECIDED.equals(statusMap.get(key));
            addBindRows(key.lotId(), group.getGroupId(), lot.getProduct(), lot.getFlow(),
                    group.getLayerStart(), group.getLayerEnd(),
                    anchorDate().plusDays(Collections.min(dayWafer.keySet())),
                    anchorDate().plusDays(Collections.max(dayWafer.keySet())),
                    mapStatus(statusMap.get(key)),
                    objectLoader.groupOriginalCandidates
                            .getOrDefault(key, objectLoader.groupCandidates.get(key)),
                    objectLoader.assignedEqpByGroup.get(key),
                    boundOrDecision ? 1 : 0, boundOrDecision ? 0 : 1,
                    sumPcs(dayWafer.values()));
        }
        for (StackingBondFreeLayerKey key : objectLoader.freeLayers) {
            StackingBondLotInput lot = objectLoader.lotOfFreeLayer.get(key);
            Map<Integer, Integer> dayWafer = objectLoader.freeLayerDayWafer.get(key);
            if (dayWafer == null || dayWafer.isEmpty()) {
                continue;
            }
            addBindRows(key.lotId(), key.layerId(), lot.getProduct(), lot.getFlow(),
                    key.layerId(), key.layerId(),
                    anchorDate().plusDays(Collections.min(dayWafer.keySet())),
                    anchorDate().plusDays(Collections.max(dayWafer.keySet())),
                    mapStatus(StackingBondStatusEnum.FREE_LAYER),
                    objectLoader.freeLayerCandidates.get(key),
                    objectLoader.assignedEqpByFreeLayer.get(key),
                    0, 1,
                    sumPcs(dayWafer.values()));
        }
    }

    /** 一段的主机台/投影机台行（承载段负载）+ 其余候选机台行（斜纹候选痕迹，LOAD_PCS=0） */
    private void addBindRows(String lotId, String stackingGroup, String productId, String flowId,
                             String layerStart, String layerEnd,
                             LocalDateTime startTime, LocalDateTime endTime, String statusEn,
                             List<String> candidates, String assignedEqp,
                             int isPrimary, int isCandidate, int loadPcs) {
        if (assignedEqp != null && !assignedEqp.isEmpty()) {
            objectLoader.resultBondRows.add(StackingBondBindRow.builder()
                    .modelVersion(objectLoader.input.getModelVersion())
                    .stackingGroup(stackingGroup)
                    .lotId(lotId)
                    .productId(productId)
                    .flowId(flowId)
                    .layerStart(layerStart)
                    .layerEnd(layerEnd)
                    .startTime(startTime)
                    .endTime(endTime)
                    .status(statusEn)
                    .loadPcs(loadPcs)
                    .eqpId(assignedEqp)
                    .isPrimary(isPrimary)
                    .isCandidate(isCandidate)
                    .build());
        }
        if (candidates == null) {
            return;
        }
        for (String candidate : candidates) {
            if (candidate.equals(assignedEqp)) {
                continue;
            }
            objectLoader.resultBondRows.add(StackingBondBindRow.builder()
                    .modelVersion(objectLoader.input.getModelVersion())
                    .stackingGroup(stackingGroup)
                    .lotId(lotId)
                    .productId(productId)
                    .flowId(flowId)
                    .layerStart(layerStart)
                    .layerEnd(layerEnd)
                    .startTime(startTime)
                    .endTime(endTime)
                    .status(statusEn)
                    .loadPcs(0)
                    .eqpId(candidate)
                    .isPrimary(0)
                    .isCandidate(1)
                    .build());
        }
    }

    /** 段总片数取整 */
    private int sumPcs(Collection<? extends Number> values) {
        int sum = 0;
        for (Number v : values) {
            sum += v == null ? 0 : (int) Math.round(v.doubleValue());
        }
        return sum;
    }

    /** 分项列下标：0=bound 1=decision 2=pending 3=free */
    private int columnIndex(String statusCn) {
        if (StackingBondStatusEnum.BOUND.equals(statusCn)) {
            return 0;
        }
        if (StackingBondStatusEnum.DECIDED.equals(statusCn)) {
            return 1;
        }
        if (StackingBondStatusEnum.PENDING.equals(statusCn)) {
            return 2;
        }
        if (StackingBondStatusEnum.FREE_LAYER.equals(statusCn)) {
            return 3;
        }
        return -1;
    }

    /** 算法中文状态 → UI 英文码 */
    private String mapStatus(String statusCn) {
        if (StackingBondStatusEnum.BOUND.equals(statusCn)) {
            return "bound";
        }
        if (StackingBondStatusEnum.DECIDED.equals(statusCn)) {
            return "decision";
        }
        if (StackingBondStatusEnum.PENDING.equals(statusCn)) {
            return "pending";
        }
        if (StackingBondStatusEnum.FREE_LAYER.equals(statusCn)) {
            return "free";
        }
        return "pending";
    }

    /** 日期锚点：入参 schedulingTime（缺省当前时间）所在日零点 */
    private LocalDateTime anchorDate() {
        LocalDateTime anchor = objectLoader.input.getSchedulingTime();
        if (anchor == null) {
            anchor = LocalDateTime.now();
        }
        return anchor.toLocalDate().atStartOfDay();
    }

    /** 读取变量的求解值（MPSolver.solutionValue 的直通封装，便于统一替换取值来源） */
    private double solutionValue(MPVariable var) {
        return var.solutionValue();
    }

    /** 求解统计日志：O1/O2/O3 实际值、各机台总负载 */
    private void logSolutionStats() {
        Map<String, Double> totalLoad = new LinkedHashMap<>();
        double peak = 0;
        Map<Integer, Double> daySpread = new TreeMap<>();
        for (String eqp : indexSet.eqpIds) {
            double sum = 0;
            for (int t : indexSet.days) {
                MPVariable lJt = vars.lJtVars.get(ModelUtils.varNameFormat(List.of(eqp, String.valueOf(t))));
                double v = lJt == null ? 0 : solutionValue(lJt);
                sum += v;
                peak = Math.max(peak, v);
            }
            totalLoad.put(eqp, sum);
        }
        double o1 = totalLoad.values().stream().mapToDouble(v -> v.doubleValue()).max().orElse(0)
                - totalLoad.values().stream().mapToDouble(v -> v.doubleValue()).min().orElse(0);
        for (int t : indexSet.days) {
            double maxV = 0;
            double minV = Double.MAX_VALUE;
            for (String eqp : indexSet.eqpIds) {
                MPVariable lJt = vars.lJtVars.get(ModelUtils.varNameFormat(List.of(eqp, String.valueOf(t))));
                double v = lJt == null ? 0 : solutionValue(lJt);
                maxV = Math.max(maxV, v);
                minV = Math.min(minV, v);
            }
            daySpread.put(t, minV == Double.MAX_VALUE ? 0 : maxV - minV);
        }
        double o3 = daySpread.values().stream().mapToDouble(v -> v.doubleValue()).sum();
        log.info("ModelSolutions 统计: O1(全线极差)={}, O2(峰值)={}, O3(日极差和)={}, 机台总负载={}, bond行={}, load行={}",
                o1, peak, o3, totalLoad, objectLoader.resultBondRows.size(), objectLoader.resultLoadRows.size());
    }
}
