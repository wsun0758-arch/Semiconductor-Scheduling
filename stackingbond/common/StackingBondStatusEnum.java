package com.pxsemi.fso.algorithm.scheduling.stackingbond.common;

/**
 * Stacking Bond 结果状态常量（对应 RESULT_STACKING_BOND.STATUS / RESULT_STACKING_BOND_LOAD.STATUS）
 * <p>STATUS 规则：group 按 layerStart 升序——已绑机台的 group=已绑定；
 * 第一个未绑 group（最早需决策者）=本次决策（唯一接入 Litho runpath 的行）；
 * 其余未绑 group=待决策（本轮投影分配，用于负载展示）；free layer=Free Layer。</p>
 */
public final class StackingBondStatusEnum {

    private StackingBondStatusEnum() {}

    /** 已绑定（group 入参携带 boundEqp） */
    public static final String BOUND = "已绑定";

    /** 本次决策（每 lot 最早未绑 group，接入 Litho 主排程 runpath 的唯一来源） */
    public static final String DECIDED = "本次决策";

    /** 待决策（其余未绑 group，本轮仅投影分配） */
    public static final String PENDING = "待决策";

    /** Free Layer */
    public static final String FREE_LAYER = "Free Layer";

    /** 持续占用（RESULT_STACKING_BOND_LOAD 专用：工艺段首天之后的负载日） */
    public static final String CONTINUOUS = "持续占用";

    /** IS_NEW_SEG：当日为新工艺段起始 */
    public static final String IS_NEW_SEG_YES = "Y";

    /** IS_NEW_SEG：当日为段内持续占用 */
    public static final String IS_NEW_SEG_NO = "N";
}
