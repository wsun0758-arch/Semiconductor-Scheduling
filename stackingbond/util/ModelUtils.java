package com.pxsemi.fso.algorithm.scheduling.stackingbond.util;

import java.util.List;

/**
 * Stacking Bond 建模工具类（变量键命名约定与 litho 一致："," join）
 */
public class ModelUtils {

    private ModelUtils() {}

    /**
     * 变量键：index 列表以 "," 连接，如 X&lot1&g1&A
     *
     * @param parts index 片段（不含变量前缀）
     * @return 变量键
     */
    public static String varNameFormat(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String idx : parts) {
            if (!first) {
                sb.append(",");
            }
            sb.append(idx);
            first = false;
        }
        return sb.toString();
    }

    /**
     * 变量键：前缀 + index 片段，如 "X" + ["lot1","g1","A"] → "X-lot1,g1,A"
     *
     * @param prefix 变量类型前缀
     * @param parts  index 片段
     * @return 变量名
     */
    public static String varName(String prefix, List<String> parts) {
        return prefix + "-" + varNameFormat(parts);
    }

    /**
     * 变量键反解：按 "," 拆分为 index 片段
     *
     * @param var 变量键（不含前缀）
     * @return index 片段数组
     */
    public static String[] varNameReformat(String var) {
        return var.split(",", -1);
    }
}
