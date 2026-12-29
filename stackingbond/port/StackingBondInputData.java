package com.pxsemi.fso.algorithm.scheduling.stackingbond.port;

import lombok.*;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Stacking Bond 算法总入参（由前处理构建，对应 Litho 的 DataInterfaceStruct）
 * <p>前处理职责：可绑机台判定、cycle time 计算、时间分组（设计文档 Step 1），
 * 产物全部固化在本对象中，算法引擎零时间推演逻辑。</p>
 */
@Data
@Accessors(chain = true)
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class StackingBondInputData {

    /** 运行成功 */
    public static final String STATUS_SUCCESS = "SUCCESS";

    /** 运行失败 */
    public static final String STATUS_FAILED = "FAILED";

    /**
     * 模型运行版本号（→ RESULT_STACKING_BOND.MODEL_VERSION）
     */
    private String modelVersion;

    /**
     * 排程运行时间（算法内部日期锚点：day 0 = 该时刻所在日；不入库）
     */
    private LocalDateTime schedulingTime;

    /**
     * 推演周期天数 T = max(30, max_i StackingBondCycleTime_i)，前处理计算；
     * StackingBondCycleTime_i = lot 到需要决策 stacking bond 的最后一层 layer 的 CT；
     * 引擎侧仅做下限防御
     */
    private int horizonDays;

    /**
     * 参与计算的 lot 列表
     */
    private List<StackingBondLotInput> lots;

    /**
     * 运行状态（求解失败时引擎置为 FAILED）
     */
    @Builder.Default
    private String status = STATUS_SUCCESS;
}
