package com.pxsemi.fso.algorithm.scheduling.stackingbond.common;

import lombok.extern.slf4j.Slf4j;

/**
 * Stacking Bond 算法配置（环境变量模式，同 ModelConfig.getIntEnv 惯例）
 * <p>求解超时：每轮上限 STACKING_BOND_TIME_LIMITS 秒，三轮总预算 STACKING_BOND_TOTAL_TIME_LIMITS 秒。</p>
 * <p>片数精度：CT 跨天分割时按各天占用比例累计取整、余数归末日（由前处理保证），片数恒为整数，
 * 引擎不做缩放。</p>
 */
@Slf4j
public class StackingBondConfig {

    private StackingBondConfig() {}

    /** MIP 求解器后端名：SCIP（默认）/ CBC */
    public static final String STACKING_BOND_SOLVER = getEnv("STACKING_BOND_SOLVER", "SCIP");

    /** 单轮求解时间上限（秒） */
    public static final int STACKING_BOND_TIME_LIMITS = getIntEnv("STACKING_BOND_TIME_LIMITS", 20);

    /** 三轮 lexicographic 求解总时间预算（秒） */
    public static final int STACKING_BOND_TOTAL_TIME_LIMITS = getIntEnv("STACKING_BOND_TOTAL_TIME_LIMITS", 60);

    /** 推演周期下限（天），文档：T = max(30, max CT) */
    public static final int STACKING_BOND_MIN_HORIZON = 30;

    /** 求解器日志开关 */
    public static final boolean ENABLE_SOLVER_OUTPUT = true;

    /** 读取字符串环境变量（null/空串降级默认值） */
    private static String getEnv(String key, String defaultVal) {
        String val = System.getenv(key);
        return (val == null || val.isEmpty()) ? defaultVal : val;
    }

    /** 读取整数环境变量（解析失败告警并降级默认值，同 ModelConfig.getIntEnv 惯例） */
    private static int getIntEnv(String key, int defaultVal) {
        String val = getEnv(key, null);
        if (val == null) {
            return defaultVal;
        }
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException e) {
            log.warn("getIntEnv 环境变量 {}='{}' 无法解析为整数，降级使用默认值 {}，原因: {}",
                    key, val, defaultVal, e.getMessage());
            return defaultVal;
        }
    }
}
