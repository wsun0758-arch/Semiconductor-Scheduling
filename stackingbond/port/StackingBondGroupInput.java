package com.pxsemi.fso.algorithm.scheduling.stackingbond.port;

import lombok.*;
import lombok.experimental.Accessors;

import java.util.List;

/**
 * Stacking Bond Group 入参（对应决策变量 X_ikj）
 * <p>group 内多层需在同一机台连续加工，整个 group 作为一个分配单元。</p>
 */
@Data
@Accessors(chain = true)
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class StackingBondGroupInput {

    /**
     * Stacking Bond Group（group k）
     */
    private String groupId;

    /**
     * 已绑机台 j0（可空；非空=已绑定，模型固定 X_ikj0=1，即设计文档约束 4）
     */
    private String boundEqp;

    /**
     * 该 group 可绑机台（前处理给定：首层配置/垂直绑定/RUNPATH 等规则判定后的结果，
     * 直接作为决策候选，不再取各层候选交集）
     */
    private List<String> candidateEqps;

    /**
     * 该工艺段起始 Layer（→ RESULT_STACKING_BOND.LAYER_START）
     */
    private String layerStart;

    /**
     * 该工艺段结束 Layer（→ RESULT_STACKING_BOND.LAYER_END）
     */
    private String layerEnd;

    /**
     * group 内各 layer（按加工顺序）
     */
    private List<StackingBondLayerInput> layers;
}
