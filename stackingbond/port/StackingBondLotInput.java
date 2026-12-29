package com.pxsemi.fso.algorithm.scheduling.stackingbond.port;

import lombok.*;
import lombok.experimental.Accessors;

import java.util.List;

/**
 * Lot 级入参：一个 lot 可含多个 stacking bond group（多工艺段）与多个 free layer，
 * 均按工艺顺序排列。
 */
@Data
@Accessors(chain = true)
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class StackingBondLotInput {

    /**
     * Lot ID
     */
    private String lotId;

    /**
     * 产品
     */
    private String product;

    /**
     * Flow
     */
    private String flow;

    /**
     * Stacking Bond Groups（按加工顺序）
     */
    private List<StackingBondGroupInput> groups;

    /**
     * Free Layers（按加工顺序）
     */
    private List<StackingBondFreeLayerInput> freeLayers;
}
