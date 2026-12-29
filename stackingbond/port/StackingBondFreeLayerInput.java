package com.pxsemi.fso.algorithm.scheduling.stackingbond.port;

import lombok.*;
import lombok.experimental.Accessors;

import java.util.List;
import java.util.Map;

/**
 * Free Layer 入参（对应决策变量 Y_ilj）
 */
@Data
@Accessors(chain = true)
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class StackingBondFreeLayerInput {

    /**
     * layer 标识（→ RESULT_STACKING_BOND.GROUP_ID）
     */
    private String layerId;

    /**
     * 该层在 stacking bond group 内的层序（fso_stacking_layer_group.LAYR_USC）；
     * 未匹配到 group 恒为空；group 内非首层未命中 LOT_VERTICAL_CONTROL 而改判为 free layer 的仍填
     */
    private Integer layerAbsSeq;

    /**
     * 所属 Stacking Bond Group（fso_stacking_layer_group.STACKING_GROUP）；
     * 未匹配到 group 恒为空；group 内非首层未命中 LOT_VERTICAL_CONTROL 而改判为 free layer 的仍填
     */
    private String stackBondGroupId;

    /**
     * 该层可绑机台
     */
    private List<String> candidateEqps;

    /**
     * FreeCycleTime_il（分钟）
     */
    private double cycleTimeMinutes;

    /**
     * 当前层剩余 CT（FreeRemainCycleTime_il0，分钟，可空）
     */
    private Double remainCtMinutes;

    /**
     * day t → 片数（跨天已按比例分割，仅含 >0 的天）
     * ——前处理 Step 1 的完整产物：t_i,freeLayer_l 集合与各天片数
     */
    private Map<Integer, Double> dayWaferCounts;

    /**
     * day t → 该天加工所用 reticle（source_product_flow.RETICLE_ID）
     * ——光标推演到哪天就记哪天，仅含有片数的天
     */
    private Map<Integer, String> dayReticleId;
}
