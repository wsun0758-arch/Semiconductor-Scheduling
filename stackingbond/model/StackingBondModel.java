package com.pxsemi.fso.algorithm.scheduling.stackingbond.model;

import com.pxsemi.fso.algorithm.message.StackingBondResultMessage;
import com.pxsemi.fso.algorithm.scheduling.litho.OrtoolsModel;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.application.StackingBondUiTableWriter;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.application.StackingBondScheduler;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondInputData;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondObjectLoader;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondPreprocessor;
import com.pxsemi.fso.common.enums.ModelRunStatusEnum;
import com.pxsemi.fso.model.Constants.Constants;
import com.pxsemi.fso.model.annotation.Model;
import com.pxsemi.fso.model.data.DataManager;
import com.pxsemi.fso.model.data.litho.handler.LithoLotData;
import com.pxsemi.fso.solver.model.data.TaskInfo;
import com.pxsemi.fso.utils.message.MessageBuffer;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Stacking Bond 模型入口（对应 LithoSchedulingModel）
 * <p>run 流程：前处理构建入参 → 引擎求解 → 校验状态 → 结果按
 * `stacking.bond.result.mode` 开关二选一落两张 UI 展示表
 * （ui_stacking_bond_day_load / ui_stacking_bond_bind_detail）：
 * <ul>
 *   <li>direct：模型内直接调用 {@link StackingBondUiTableWriter#write}（同事务写库）；</li>
 *   <li>message（默认）：发布 {@link StackingBondResultMessage}，fso-job 监听器委托 writer 写库。</li>
 * </ul>
 * AlgorithmTaskExecutor 通过 {@link OrtoolsModel} 接口自动分流，无需改 executor。</p>
 */
@Slf4j
@Component
@Model("stackingBond")
public class StackingBondModel implements OrtoolsModel {

    /** 开关取值：direct */
    private static final String MODE_DIRECT = "direct";

    /** 结果落库方式开关：direct=算法内直接写 UI 两表；message=发消息由 fso-job 监听写（默认） */
    @Value("${stacking.bond.result.mode:message}")
    private String resultMode;

    private final StackingBondPreprocessor preprocessor;

    private final StackingBondUiTableWriter uiTableWriter;

    private MessageBuffer messageBuffer;

    public StackingBondModel(StackingBondPreprocessor preprocessor,
                             StackingBondUiTableWriter uiTableWriter) {
        this.preprocessor = preprocessor;
        this.uiTableWriter = uiTableWriter;
    }

    /** setter 注入（对应 LithoSchedulingModel.setMessageBuffer，避免循环依赖） */
    public void setMessageBuffer(MessageBuffer messageBuffer) {
        this.messageBuffer = messageBuffer;
    }

    /**
     * 模型唯一对外入口（AlgorithmTaskExecutor 按 @Model("stackingBond") 自动分流调用）：
     * <ol>
     *   <li>MDC/DataManager 会话初始化（照 LithoSchedulingModel 模板，taskInfo null 返回 Abnormal）</li>
     *   <li>preprocessor.build 构建入参</li>
     *   <li>schedulingTime 兜底（算法内部日期锚点，不入库）</li>
     *   <li>StackingBondScheduler.mainScheduler 求解</li>
     *   <li>校验 status=SUCCESS，失败返回 Abnormal</li>
     *   <li>组装结果消息，按 stacking.bond.result.mode 开关：direct 写 UI 两表 / message 发布消息</li>
     *   <li>finally 清理 MDC 与 DataManager 会话</li>
     * </ol>
     */
    @Override
    public ModelRunStatusEnum run(TaskInfo taskInfo) throws Exception {
        // taskInfo 为 null 时后续 getSessionId/getModel 直接 NPE：记录并提前返回异常状态
        if (taskInfo == null) {
            log.error("stacking bond run 入参 taskInfo 为 null, 无法执行排程");
            return ModelRunStatusEnum.Abnormal;
        }
        boolean initDataManager = false;
        DataManager dm;
        if (MDC.get(Constants.SESSION_ID) == null) {
            MDC.put(Constants.SESSION_ID, taskInfo.getSessionId());
            dm = DataManager.getInstance(taskInfo.getConfigMap(), taskInfo.getModel(), taskInfo.getScene());
            initDataManager = true;
        } else {
            dm = DataManager.getSession();
            dm.setConfigMap(taskInfo.getConfigMap());
            dm.setModel(taskInfo.getModel());
            dm.setScene(taskInfo.getScene());
        }
        try {
            StackingBondInputData input = preprocessor.build(taskInfo, dm);
            if (input.getSchedulingTime() == null) {
                input.setSchedulingTime(Constants.SCHEDULE_TIME);
            }
            StackingBondObjectLoader objectLoader = StackingBondScheduler.mainScheduler(input);
            if (!StackingBondInputData.STATUS_SUCCESS.equals(input.getStatus())) {
                log.error("stacking bond scheduler failed, model:{}, status:{}",
                        taskInfo.getModel(), input.getStatus());
                return ModelRunStatusEnum.Abnormal;
            }
            Map<String, StackingBondResultMessage.StackingBondLotMeta> lotMetas = collectLotMetas(taskInfo);
            StackingBondResultMessage message = new StackingBondResultMessage(
                    taskInfo.getModel(),
                    input.getModelVersion(),
                    input.getSchedulingTime(),
                    objectLoader.resultBondRows,
                    objectLoader.resultLoadRows,
                    lotMetas);
            if (MODE_DIRECT.equalsIgnoreCase(resultMode)) {
                // direct：算法内直接落两张 UI 表（同事务）
                uiTableWriter.write(message);
                log.info("stacking bond ui tables saved directly, model:{}, modelVersion:{}, bondRows:{}, loadRows:{}",
                        taskInfo.getModel(), input.getModelVersion(),
                        objectLoader.resultBondRows.size(), objectLoader.resultLoadRows.size());
            } else {
                // message（默认）：发消息由 fso-job 监听器委托 writer 落库
                publishResult(message, taskInfo);
            }
            return ModelRunStatusEnum.Success;
        } catch (Exception e) {
            // 记录 model/sessionId 等关键上下文，rethrow 保持原有异常传播行为
            log.error("stacking bond run 执行失败, model:{}, sessionId:{}",
                    taskInfo.getModel(), taskInfo.getSessionId(), e);
            throw e;
        } finally {
            if (initDataManager) {
                MDC.remove(Constants.SESSION_ID);
                DataManager.clearSession(taskInfo.getSessionId());
            }
        }
    }

    /**
     * 结果发布消息（fso-job MergeStackingBondUiListener 监听，委托 StackingBondUiTableWriter
     * 转换写两张 UI 展示表）。使用带 errorHandler 的重试发布；发布失败仅告警，
     * 不影响模型运行状态。
     */
    private void publishResult(StackingBondResultMessage message, TaskInfo taskInfo) {
        if (messageBuffer == null) {
            log.warn("stacking bond messageBuffer is null, skip publish, model:{}", taskInfo.getModel());
            return;
        }
        Consumer<Throwable> errorHandler = ex -> log.error(
                "stacking bond publish result failed after retries, model:{}, modelVersion:{}",
                taskInfo.getModel(), message.getModelVersion(), ex);
        messageBuffer.publishMessage(message, errorHandler);
        log.info("stacking bond result published, model:{}, modelVersion:{}, bondRows:{}, loadRows:{}",
                taskInfo.getModel(), message.getModelVersion(),
                message.getBondRows().size(), message.getLoadRows().size());
    }

    /** 会话内 lot 元数据（stage/step），供 UI 明细表筛选用；缺失按空处理 */
    private Map<String, StackingBondResultMessage.StackingBondLotMeta> collectLotMetas(TaskInfo taskInfo) {
        try {
            List<LithoLotData> lotDataList = DataManager.getSession() == null
                    ? Collections.emptyList() : DataManager.getSession().getList(LithoLotData.class);
            Map<String, StackingBondResultMessage.StackingBondLotMeta> metas = new HashMap<>();
            if (lotDataList != null) {
                for (LithoLotData lot : lotDataList) {
                    if (lot == null || lot.getLotId() == null) {
                        continue;
                    }
                    metas.put(lot.getLotId(), new StackingBondResultMessage.StackingBondLotMeta(
                            lot.getStage(), lot.getStepSeq()));
                }
            }
            return metas;
        } catch (Exception e) {
            log.warn("stacking bond collect lot metas error, model:{}, 按空元数据处理", taskInfo.getModel(), e);
            return Collections.emptyMap();
        }
    }
}
