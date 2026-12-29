package com.pxsemi.fso.algorithm.scheduling.stackingbond.application;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.pxsemi.fso.algorithm.message.StackingBondResultMessage;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.entity.StackingBondDayLoadRow;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.entity.StackingBondBindRow;
import com.pxsemi.fso.common.conf.mapper.UiStackingBondBindDetailMapper;
import com.pxsemi.fso.common.conf.mapper.UiStackingBondDayLoadMapper;
import com.pxsemi.fso.common.domain.UiStackingBondBindDetail;
import com.pxsemi.fso.common.domain.UiStackingBondDayLoad;
import com.pxsemi.fso.utils.CollectionUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Stacking Bond UI 两表统一落库器（direct / message 两种落库方式共用）。
 *
 * <p>算法结果行在 ModelSolutions 里已按 UI 表行形状直接生成
 * （StackingBondDayLoadRow = UI_STACKING_BOND_DAY_LOAD 行、StackingBondBindRow =
 * UI_STACKING_BOND_BIND_DETAIL 行），本类不做转换，仅：</p>
 * <ul>
 *   <li>补 SCHEDULING_TIME（批次）与审计字段；</li>
 *   <li>绑定明细行 STAGE/STEP 由消息 lot 元数据补全（引擎入参无此信息）；</li>
 *   <li>同批按 SCHEDULING_TIME 先删后插保证幂等。</li>
 * </ul>
 * <p>按 `stacking.bond.result.mode` 开关进入本类：direct=算法模型内直接调用；
 * message=fso-job 监听器委托调用。</p>
 */
@Slf4j
@Component
public class StackingBondUiTableWriter {

    @Autowired
    private UiStackingBondDayLoadMapper dayLoadMapper;

    @Autowired
    private UiStackingBondBindDetailMapper bindDetailMapper;

    /**
     * 结果行落两张 UI 表（同事务：同批先删后插幂等）。
     *
     * @param message 结果载体（UI 行形状结果行 + schedulingTime + modelVersion + lot 元数据）
     */
    @Transactional(rollbackFor = Exception.class)
    public void write(StackingBondResultMessage message) {
        List<StackingBondBindRow> bondRows = message.getBondRows();
        List<StackingBondDayLoadRow> loadRows = message.getLoadRows();
        if (CollectionUtils.isEmpty(bondRows) && CollectionUtils.isEmpty(loadRows)) {
            log.warn("stacking bond result empty, skip write, model:{}", message.getModelName());
            return;
        }

        LocalDateTime schedulingTime = message.getSchedulingTime() == null
                ? LocalDateTime.now() : message.getSchedulingTime();
        LocalDateTime now = LocalDateTime.now();

        List<UiStackingBondDayLoad> dayLoadEntities = new ArrayList<>();
        for (StackingBondDayLoadRow row : safeList(loadRows)) {
            if (row.getEqpId() == null || row.getEqpId().isEmpty()) {
                continue;
            }
            dayLoadEntities.add(UiStackingBondDayLoad.builder()
                    .schedulingTime(schedulingTime)
                    .eqpId(row.getEqpId())
                    .startTime(row.getStartTime())
                    .endTime(row.getEndTime())
                    .boundLoad(row.getBoundLoad())
                    .decisionLoad(row.getDecisionLoad())
                    .pendingLoad(row.getPendingLoad())
                    .freeLoad(row.getFreeLoad())
                    .totalLoad(row.getTotalLoad())
                    .candidateFreeAvg(row.getCandidateFreeAvg())
                    .hasNewSegment(row.getHasNewSegment())
                    .isEqpUnavailable(row.getIsEqpUnavailable())
                    .createdBy("stackingBond")
                    .createdTime(now)
                    .updatedBy("stackingBond")
                    .updatedTime(now)
                    .isDelete(0)
                    .build());
        }

        List<UiStackingBondBindDetail> bindEntities = new ArrayList<>();
        for (StackingBondBindRow row : safeList(bondRows)) {
            if (row.getLotId() == null || row.getStackingGroup() == null) {
                continue;
            }
            StackingBondResultMessage.StackingBondLotMeta meta = message.getLotMetas() == null
                    ? null : message.getLotMetas().get(row.getLotId());
            bindEntities.add(UiStackingBondBindDetail.builder()
                    .schedulingTime(schedulingTime)
                    .modelVersion(row.getModelVersion())
                    .stackingGroup(row.getStackingGroup())
                    .lotId(row.getLotId())
                    .productId(row.getProductId())
                    .flowId(row.getFlowId())
                    .stage(meta == null ? null : meta.getStage())
                    .step(meta == null ? null : meta.getStep())
                    .layerStart(row.getLayerStart())
                    .layerEnd(row.getLayerEnd())
                    .startTime(row.getStartTime())
                    .endTime(row.getEndTime())
                    .status(row.getStatus())
                    .loadPcs(row.getLoadPcs() == null ? 0 : row.getLoadPcs())
                    .eqpId(row.getEqpId())
                    .isPrimary(row.getIsPrimary() == null ? 0 : row.getIsPrimary())
                    .isCandidate(row.getIsCandidate() == null ? 0 : row.getIsCandidate())
                    .createdBy("stackingBond")
                    .createdTime(now)
                    .updatedBy("stackingBond")
                    .updatedTime(now)
                    .isDelete(0)
                    .build());
        }

        // 同批重投幂等：先删后插
        bindDetailMapper.delete(new QueryWrapper<UiStackingBondBindDetail>().lambda()
                .eq(UiStackingBondBindDetail::getSchedulingTime, schedulingTime));
        dayLoadMapper.delete(new QueryWrapper<UiStackingBondDayLoad>().lambda()
                .eq(UiStackingBondDayLoad::getSchedulingTime, schedulingTime));
        for (UiStackingBondBindDetail entity : bindEntities) {
            bindDetailMapper.insert(entity);
        }
        for (UiStackingBondDayLoad entity : dayLoadEntities) {
            dayLoadMapper.insert(entity);
        }
        log.info("stacking bond ui tables saved, model:{}, bindRows:{}, dayLoadRows:{}, schedulingTime:{}",
                message.getModelName(), bindEntities.size(), dayLoadEntities.size(), schedulingTime);
    }

    private <T> List<T> safeList(List<T> list) {
        return list == null ? List.of() : list;
    }
}
