package com.pxsemi.fso.algorithm.scheduling.stackingbond.engine.mip;

import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondFreeLayerKey;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondGroupKey;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondObjectLoader;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;

/**
 * Stacking Bond MIP 建模索引（对应 Litho engine/cp/ModelIndex）
 * <p>索引来源全部由 ObjectLoader 归一化完成，本类补充模型级派生量（推演天数数组、负载上界）。</p>
 */
@Slf4j
public class ModelIndex {

    public final StackingBondObjectLoader objectLoader;

    /** 机台全集 j */
    public List<String> eqpIds;

    /** 参与建模的 group 列表（按输入顺序） */
    public List<StackingBondGroupKey> groups;

    /** 参与建模的 free layer 列表 */
    public List<StackingBondFreeLayerKey> freeLayers;

    /** 推演周期天数 T */
    public int horizonDays;

    /** 推演天数数组 0..T-1 */
    public int[] days;

    /** 负载变量上界：全部片数之和 + 1（安全上界） */
    public long maxLoadBound;

    /**
     * 构造建模索引。
     *
     * @param objectLoader 归一化后的入参装载器（索引数据来源）
     */
    public ModelIndex(StackingBondObjectLoader objectLoader) {
        this.objectLoader = objectLoader;
    }

    /**
     * 构建模型级派生索引：从装载器取机台集/group/freeLayer 列表与推演周期，
     * 生成天数数组 days[0..T-1]，并按全部片数之和计算负载变量安全上界 maxLoadBound。
     */
    public void buildIndex() {
        this.eqpIds = objectLoader.eqpIds;
        this.groups = objectLoader.groups;
        this.freeLayers = objectLoader.freeLayers;
        this.horizonDays = objectLoader.horizonDays;
        this.days = new int[horizonDays];
        long totalPcs = 0;
        for (Map<Integer, Integer> dayWafer : objectLoader.groupDayWafer.values()) {
            for (int pcs : dayWafer.values()) {
                totalPcs += pcs;
            }
        }
        for (Map<Integer, Integer> dayWafer : objectLoader.freeLayerDayWafer.values()) {
            for (int pcs : dayWafer.values()) {
                totalPcs += pcs;
            }
        }
        this.maxLoadBound = totalPcs + 1;
        for (int t = 0; t < horizonDays; t++) {
            days[t] = t;
        }
        log.info("ModelIndex 构建完成: eqpIds={}, groups={}, freeLayers={}, horizonDays={}, maxLoadBound={}",
                eqpIds.size(), groups.size(), freeLayers.size(), horizonDays, maxLoadBound);
    }
}
