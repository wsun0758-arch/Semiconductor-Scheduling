package com.pxsemi.fso.algorithm.scheduling.stackingbond.entity;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.*;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;

/**
 * Stacking Bond 绑定明细结果行（= UI_STACKING_BOND_BIND_DETAIL 行形状）。
 * 由 ModelSolutions.buildLoadRows 直接生成（主机台/投影机台行 + 候选机台行），
 * 随 {@link com.pxsemi.fso.algorithm.message.StackingBondResultMessage} 传递，
 * 由 StackingBondUiTableWriter 补列后落库，不做转换。
 * 每 (段, 机台) 一行；STAGE/STEP 由消息 lot 元数据在落库侧补全。
 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class StackingBondBindRow {

    private String modelVersion;

    /**
     * Stacking Bond Group 编号（free layer 行为其 layerId）
     */
    private String stackingGroup;

    /**
     * Lot ID
     */
    private String lotId;

    /**
     * 产品（筛选用）
     */
    private String productId;

    /**
     * Flow（筛选用）
     */
    private String flowId;

    /**
     * Stage（筛选用）
     */
    private String stage;

    /**
     * Step 站点（筛选用）
     */
    private String step;

    /**
     * 该工艺段起始 Layer
     */
    private String layerStart;

    /**
     * 该工艺段结束 Layer
     */
    private String layerEnd;

    /**
     * 段开始加工时间（= 段内最早 LOAD_DATE）
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private LocalDateTime startTime;

    /**
     * 段结束加工时间（= 段内最晚 LOAD_DATE）
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private LocalDateTime endTime;

    /**
     * 该机台维度状态：bound/decision/pending/free
     */
    private String status;

    /**
     * 落在该机台的负载片数（pics）
     */
    private Integer loadPcs;

    /**
     * 本行对应机台
     */
    private String eqpId;

    /**
     * 是否主机台（bound/decision 的承接机台）：1是 0否
     */
    private Integer isPrimary;

    /**
     * 是否候选机台（斜纹格）：1是 0否
     */
    private Integer isCandidate;
}
