package com.pxsemi.fso.algorithm.scheduling.stackingbond.port;

import lombok.*;
import lombok.experimental.Accessors;

import java.util.Map;

/**
 * Stacking Bond Group 内 layer 入参（前处理 Step 1 时间分组的完整产物）
 */
@Data
@Accessors(chain = true)
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class StackingBondLayerInput {

    /**
     * layer 标识（layerSeq / layerId）
     */
    private String layerSeq;

    /**
     * 该层在 stacking bond group 内的层序（fso_stacking_layer_group.LAYR_USC）
     */
    private Integer layerAbsSeq;

    /**
     * 所属 Stacking Bond Group（fso_stacking_layer_group.STACKING_GROUP）
     */
    private String stackBondGroupId;

    /**
     * 该层可绑机台（scanner step 已绑口径的 CT 已折算进 cycleTimeMinutes）
     */
    private java.util.List<String> candidateEqps;

    /**
     * CycleTime_ikm（分钟；scanner step 已绑=该机台 recipe CT / 未绑=候选机台 recipe CT 平均，
     * 非 scanner=recipe/capability 平均）
     */
    private double cycleTimeMinutes;

    /**
     * 当前层剩余 CT（StackRemainCycleTime_ikm0，分钟，可空=无剩余时间分组）
     */
    private Double remainCtMinutes;

    /**
     * WaferCount_ikmt：day t → 片数（跨天已按比例分割，仅含 >0 的天）
     * ——前处理 Step 1 的完整产物：t_i,stackingBond_km 集合与各天片数
     */
    private Map<Integer, Double> dayWaferCounts;

    /**
     * day t → 该天加工所用 reticle（source_product_flow.RETICLE_ID）
     * ——光标推演到哪天就记哪天，仅含有片数的天
     */
    private Map<Integer, String> dayReticleId;
}
