package com.pxsemi.fso.algorithm.scheduling.stackingbond.application;

import com.pxsemi.fso.algorithm.scheduling.stackingbond.engine.StackingBondEngine;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondInputData;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondObjectLoader;
import lombok.extern.slf4j.Slf4j;

/**
 * Stacking Bond 调度入口（对应 Litho MainScheduler）
 * <p>装载入参 → 运行 MIP 引擎（三轮 lexicographic）→ 返回装载器（含结果行容器）。
 * 求解失败时引擎已将 input.status 置为 FAILED。</p>
 */
@Slf4j
public class StackingBondScheduler {

    private StackingBondScheduler() {}

    /**
     * @param input 前处理构建的入参
     * @return 装载器（resultBondRows / resultLoadRows 为解解释结果）
     */
    public static StackingBondObjectLoader mainScheduler(StackingBondInputData input) {
        StackingBondObjectLoader objectLoader = new StackingBondObjectLoader(input);
        StackingBondEngine engine = new StackingBondEngine(objectLoader);
        boolean solved = engine.run();
        if (!solved) {
            input.setStatus(StackingBondInputData.STATUS_FAILED);
        }
        return objectLoader;
    }
}
