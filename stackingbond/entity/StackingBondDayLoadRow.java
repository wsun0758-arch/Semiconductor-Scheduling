package com.pxsemi.fso.algorithm.scheduling.stackingbond.entity;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.*;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;

/**
 * Stacking Bond 机台负载矩阵结果行（= UI_STACKING_BOND_DAY_LOAD 行形状）。
 * 由 ModelSolutions.buildBondRows 直接生成（跨 lot 聚合 + 相邻等值天合并），
 * 随 {@link com.pxsemi.fso.algorithm.message.StackingBondResultMessage} 传递，
 * 由 StackingBondUiTableWriter 补列后落库，不做转换。
 * 每 (机台, 等值负载段) 一行，段内各天展示值相同。
 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class StackingBondDayLoadRow {

    private String modelVersion;
    /**
     * 机台
     */
    private String eqpId;

    /**
     * 段开始时间（算法输出）
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private LocalDateTime startTime;

    /**
     * 段结束时间（算法输出）
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private LocalDateTime endTime;

    /**
     * 已绑负载（pics）
     */
    private Integer boundLoad;

    /**
     * 本次决策负载（pics）
     */
    private Integer decisionLoad;

    /**
     * 待决策负载（pics）
     */
    private Integer pendingLoad;

    /**
     * Free Layer 候选负载（pics）
     */
    private Integer freeLoad;

    /**
     * 负载合计（四项之和）
     */
    private Integer totalLoad;

    /**
     * 候选+Free 日均值（悬停箱型图用）
     */
    private Double candidateFreeAvg;

    /**
     * 段首标记：1=该段为新段起始（格子左侧竖线）；0=持续占用
     */
    private Integer hasNewSegment;

    /**
     * 机台当日不可用：1是 0否
     */
    private Integer isEqpUnavailable;
}
