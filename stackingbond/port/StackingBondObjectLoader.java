package com.pxsemi.fso.algorithm.scheduling.stackingbond.port;

import com.pxsemi.fso.algorithm.scheduling.stackingbond.common.StackingBondConfig;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.entity.StackingBondDayLoadRow;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.entity.StackingBondBindRow;
import lombok.extern.slf4j.Slf4j;

import java.util.*;

/**
 * Stacking Bond 入参装载器（对应 Litho 的 ObjectLoader）：
 * 校验/归一化入参并派生建模索引（候选机台由前处理给定、group 天片数），
 * 同时持有解解释的输出容器。
 * <p>片数处理：前处理已保证跨天分割按各天占用比例累计取整、余数归末日（整数片数），
 * 此处再做防御性 floor。</p>
 */
@Slf4j
public class StackingBondObjectLoader {

    /** 原始入参 */
    public final StackingBondInputData input;

    /** 推演周期天数（已按 MIN_HORIZON 兜底，不设上限） */
    public final int horizonDays;

    /** 参与负载均衡的机台全集 = 所有 group 与 free layer 可选机台的并集（由候选派生，不由入参指定） */
    public final List<String> eqpIds;

    /** 参与建模的 group（按输入顺序；无候选或无正片数天的已剔除） */
    public final List<StackingBondGroupKey> groups = new ArrayList<>();

    /** 参与建模的 free layer */
    public final List<StackingBondFreeLayerKey> freeLayers = new ArrayList<>();

    /** group → 候选机台（已绑 group 收缩为 [boundEqp]，建模用） */
    public final Map<StackingBondGroupKey, List<String>> groupCandidates = new LinkedHashMap<>();

    /** group → 原始候选机台（收缩前，落库 CANDIDATE_EQP 列用） */
    public final Map<StackingBondGroupKey, List<String>> groupOriginalCandidates = new LinkedHashMap<>();

    /** free layer → 候选机台 */
    public final Map<StackingBondFreeLayerKey, List<String>> freeLayerCandidates = new LinkedHashMap<>();

    /** group → (day t → 该天处理片数，lot 不同 layer 不会同天加工、直接按天取值，仅 >0) */
    public final Map<StackingBondGroupKey, Map<Integer, Integer>> groupDayWafer = new LinkedHashMap<>();

    /** free layer → (day t → 片数，仅 >0) */
    public final Map<StackingBondFreeLayerKey, Map<Integer, Integer>> freeLayerDayWafer = new LinkedHashMap<>();

    /** group → 原始入参 */
    public final Map<StackingBondGroupKey, StackingBondGroupInput> groupInputs = new LinkedHashMap<>();

    /** group → lot 信息 */
    public final Map<StackingBondGroupKey, StackingBondLotInput> lotOfGroup = new LinkedHashMap<>();

    /** free layer → 原始入参 */
    public final Map<StackingBondFreeLayerKey, StackingBondFreeLayerInput> freeLayerInputs = new LinkedHashMap<>();

    /** free layer → lot 信息 */
    public final Map<StackingBondFreeLayerKey, StackingBondLotInput> lotOfFreeLayer = new LinkedHashMap<>();

    // ===== 解解释输出容器 =====

    /** 求解后：group → 分配机台 */
    public final Map<StackingBondGroupKey, String> assignedEqpByGroup = new LinkedHashMap<>();

    /** 求解后：free layer → 分配机台 */
    public final Map<StackingBondFreeLayerKey, String> assignedEqpByFreeLayer = new LinkedHashMap<>();

    /** 绑定明细表行（UI_STACKING_BOND_BIND_DETAIL 行形状） */
    public final List<StackingBondBindRow> resultBondRows = new ArrayList<>();

    /** 机台负载矩阵行（UI_STACKING_BOND_DAY_LOAD 行形状） */
    public final List<StackingBondDayLoadRow> resultLoadRows = new ArrayList<>();

    /**
     * 装载入参：推演周期钳制 → 逐 lot 装载 group/free layer（候选交集、已绑收缩、
     * 天片数聚合、候选补入总机台集）。候选为空或无正片数天的段剔除并告警。
     *
     * @param input 前处理构建的入参
     */
    public StackingBondObjectLoader(StackingBondInputData input) {
        this.input = input;
        this.horizonDays = normalizeHorizon(input.getHorizonDays());
        // eqpIds 由装载过程中 addCandidateEqps 从各段候选机台并集派生
        this.eqpIds = new ArrayList<>();
        if (input.getLots() == null) {
            return;
        }
        for (StackingBondLotInput lot : input.getLots()) {
            if (lot == null) {
                log.warn("StackingBondObjectLoader 入参存在 null lot，跳过");
                continue;
            }
            loadGroups(lot);
            loadFreeLayers(lot);
        }
        log.info("StackingBondObjectLoader 装载完成: horizonDays={}, eqpIds={}, groups={}, freeLayers={}",
                horizonDays, eqpIds.size(), groups.size(), freeLayers.size());
    }

    /** 推演周期防御钳制：不足下限按 MIN_HORIZON 兜底（不设上限） */
    private int normalizeHorizon(int horizonDays) {
        if (horizonDays < StackingBondConfig.STACKING_BOND_MIN_HORIZON) {
            log.warn("StackingBondObjectLoader 推演周期 {} < 下限 {}，按 {} 兜底",
                    horizonDays, StackingBondConfig.STACKING_BOND_MIN_HORIZON,
                    StackingBondConfig.STACKING_BOND_MIN_HORIZON);
            return StackingBondConfig.STACKING_BOND_MIN_HORIZON;
        }
        return horizonDays;
    }

    /**
     * 装载单个 lot 的全部 group：候选机台直接取前处理给定的 group.candidateEqps；
     * 已绑 group 收缩为 [boundEqp]（boundEqp 不在候选则补入防不可行）；
     * 天片数直接取各 layer 该天的处理片数（lot 不同 layer 不会在同一天加工，不跨 layer 求和，
     * 同天冲突视为数据异常告警并取后出现值）；候选空或无正片数天剔除告警。
     */
    private void loadGroups(StackingBondLotInput lot) {
        if (lot.getGroups() == null) {
            return;
        }
        for (StackingBondGroupInput group : lot.getGroups()) {
            if (group == null || group.getGroupId() == null) {
                log.warn("StackingBondObjectLoader 存在 null group 或 groupId 为空, lot:{}", lot.getLotId());
                continue;
            }
            StackingBondGroupKey key = new StackingBondGroupKey(lot.getLotId(), group.getGroupId());

            // 候选 = 前处理给定的 group 候选机台（去重）；已绑 group 收缩为 [boundEqp]
            List<String> candidates = group.getCandidateEqps() == null
                    ? new ArrayList<>() : new ArrayList<>(new LinkedHashSet<>(group.getCandidateEqps()));
            List<String> groupCands;
            if (group.getBoundEqp() != null && !group.getBoundEqp().isEmpty()) {
                if (!candidates.contains(group.getBoundEqp())) {
                    // 防不可行：boundEqp 不在候选时补入
                    log.warn("StackingBondObjectLoader 已绑机台 {} 不在 group 候选内, lot:{}, group:{}，补入候选",
                            group.getBoundEqp(), lot.getLotId(), group.getGroupId());
                    candidates.add(group.getBoundEqp());
                }
                groupCands = List.of(group.getBoundEqp());
            } else {
                if (candidates.isEmpty()) {
                    log.warn("StackingBondObjectLoader group 候选机台为空, lot:{}, group:{}，剔除该 group",
                            lot.getLotId(), group.getGroupId());
                    continue;
                }
                groupCands = candidates;
            }

            // group 天片数：直接取该天 layer 的处理片数（lot 不同 layer 不会同天加工，不求和；
            // 仅推演周期内、>0 的天保留；同天冲突为数据异常，告警并取后出现值）
            Map<Integer, Integer> dayWafer = new TreeMap<>();
            for (StackingBondLayerInput layer : group.getLayers() == null
                    ? Collections.<StackingBondLayerInput>emptyList() : group.getLayers()) {
                if (layer == null || layer.getDayWaferCounts() == null) {
                    continue;
                }
                for (Map.Entry<Integer, Double> e : layer.getDayWaferCounts().entrySet()) {
                    int t = e.getKey();
                    if (t < 0 || t >= horizonDays) {
                        continue;
                    }
                    int pcs = toIntPcs(e.getValue());
                    if (pcs <= 0) {
                        continue;
                    }
                    Integer exist = dayWafer.putIfAbsent(t, pcs);
                    if (exist != null) {
                        log.warn("StackingBondObjectLoader lot 不同 layer 同天加工（预期不会发生）, lot:{}, group:{}, layer:{}, day:{}，同天已存在片数 {}，取后出现值 {}",
                                lot.getLotId(), group.getGroupId(), layer.getLayerSeq(), t, exist, pcs);
                    }
                }
            }
            if (dayWafer.isEmpty()) {
                log.warn("StackingBondObjectLoader group 无正片数天, lot:{}, group:{}，剔除该 group",
                        lot.getLotId(), group.getGroupId());
                continue;
            }

            this.groups.add(key);
            this.groupCandidates.put(key, new ArrayList<>(new LinkedHashSet<>(groupCands)));
            this.groupOriginalCandidates.put(key, new ArrayList<>(new LinkedHashSet<>(candidates)));
            this.groupDayWafer.put(key, dayWafer);
            this.groupInputs.put(key, group);
            this.lotOfGroup.put(key, lot);
            addCandidateEqps(groupCands);
        }
    }

    /**
     * 装载单个 lot 的全部 free layer：候选机台去重、天片数直接按天取值
     * （不同 free layer 不会在同一天累计片数，每个 free layer 独立成段，不跨段求和；
     * 同天冲突视为数据异常告警），候选空或无正片数天剔除告警。
     */
    private void loadFreeLayers(StackingBondLotInput lot) {
        if (lot.getFreeLayers() == null) {
            return;
        }
        for (StackingBondFreeLayerInput freeLayer : lot.getFreeLayers()) {
            if (freeLayer == null || freeLayer.getLayerId() == null) {
                log.warn("StackingBondObjectLoader 存在 null free layer 或 layerId 为空, lot:{}", lot.getLotId());
                continue;
            }
            StackingBondFreeLayerKey key = new StackingBondFreeLayerKey(lot.getLotId(), freeLayer.getLayerId());
            List<String> candidates = freeLayer.getCandidateEqps() == null
                    ? Collections.emptyList() : new ArrayList<>(new LinkedHashSet<>(freeLayer.getCandidateEqps()));
            if (candidates.isEmpty()) {
                log.warn("StackingBondObjectLoader free layer 候选机台为空, lot:{}, layer:{}，剔除该 free layer",
                        lot.getLotId(), freeLayer.getLayerId());
                continue;
            }
            // free layer 天片数：直接按天取值（不同 free layer 不会同天累计，不跨段求和；
            // 仅推演周期内、>0 的天保留；同天冲突为数据异常，告警并取后出现值）
            Map<Integer, Integer> dayWafer = new TreeMap<>();
            if (freeLayer.getDayWaferCounts() != null) {
                for (Map.Entry<Integer, Double> e : freeLayer.getDayWaferCounts().entrySet()) {
                    int t = e.getKey();
                    if (t < 0 || t >= horizonDays) {
                        continue;
                    }
                    int pcs = toIntPcs(e.getValue());
                    if (pcs <= 0) {
                        continue;
                    }
                    Integer exist = dayWafer.putIfAbsent(t, pcs);
                    if (exist != null) {
                        log.warn("StackingBondObjectLoader free layer 同天出现多次片数（预期不会发生）, lot:{}, layer:{}, day:{}，同天已存在片数 {}，取后出现值 {}",
                                lot.getLotId(), freeLayer.getLayerId(), t, exist, pcs);
                    }
                }
            }
            if (dayWafer.isEmpty()) {
                log.warn("StackingBondObjectLoader free layer 无正片数天, lot:{}, layer:{}，剔除该 free layer",
                        lot.getLotId(), freeLayer.getLayerId());
                continue;
            }
            this.freeLayers.add(key);
            this.freeLayerCandidates.put(key, candidates);
            this.freeLayerDayWafer.put(key, dayWafer);
            this.freeLayerInputs.put(key, freeLayer);
            this.lotOfFreeLayer.put(key, lot);
            addCandidateEqps(candidates);
        }
    }

    /** 候选机台补入总机台集 eqpIds（保证 L_jt 稠密覆盖与空闲机台参与均衡） */
    private void addCandidateEqps(List<String> candidates) {
        for (String eqp : candidates) {
            if (eqp != null && !eqp.isEmpty() && !this.eqpIds.contains(eqp)) {
                this.eqpIds.add(eqp);
            }
        }
    }

    /** 防御性取整：前处理已保证整数片数（第一天 floor、余数归后一天），此处兜底 */
    private int toIntPcs(double pcs) {
        return (int) Math.floor(pcs + 1e-6);
    }
}
