package com.pxsemi.fso.algorithm.scheduling.stackingbond.port;

import com.pxsemi.fso.model.data.DataManager;
import com.pxsemi.fso.solver.model.data.TaskInfo;

/**
 * Stacking Bond 前处理接口（实现：{@link StackingBondPreprocessorImpl}）
 * <p>前处理职责（设计文档"预处理设计/整体流程逻辑"）：</p>
 * <ol>
 *   <li>从 SOURCE_PRODUCT_FLOW 获取待排 lot 当前 step 的 layer</li>
 *   <li>layer → stacking bond group 匹配（ETCMLAYRRELT / FSO_STACKING_LAYER_GROUP，
 *       FINISH_GOOD_ID + TECHNOLOGY 五级优先级匹配；未匹配 → free layer；
 *       group 内非首层在 LOT_VERTICAL_CONTROL 匹配不到绑定机台 → 同样按 free layer 输出）</li>
 *   <li>可绑机台判定：首层（LITHO_RETICLE_FIRST_LAYER_USER_CONFIG）/
 *       非首层（LOT_VERTICAL_CONTROL / FSO_LOT_VERTICAL_CONTROL）/
 *       free layer（PS：当站可选 ∩ RUNPATH；SN：LITHO_PE_SETUP_RUNPATH_CONFIG）/
 *       group 内 free layer（PRE_TOOL + PARA_ENABLE → NOW_TOOL）</li>
 *   <li>cycle time 计算（非 scanner=recipe/capability 平均；scanner 已绑/未绑口径）</li>
 *   <li>时间分组（Step 1）：按剩余 CT 与 CT 推演各 t_i,stackingBond_km / t_i,freeLayer_l，
 *       跨天按比例分割片数 → dayWaferCounts</li>
 * </ol>
 */
public interface StackingBondPreprocessor {

    /**
     * 构建算法入参。
     *
     * @param taskInfo 任务信息（sessionId/configMap/model/scene）
     * @param dm       数据管理器会话（装载前处理所需数据类）
     * @return 完整的 StackingBondInputData（dayWaferCounts 已含跨天分割）
     */
    StackingBondInputData build(TaskInfo taskInfo, DataManager dm);
}
