package com.pxsemi.fso.algorithm.scheduling.stackingbond.engine.mip;

import com.google.ortools.Loader;
import com.google.ortools.linearsolver.MPConstraint;
import com.google.ortools.linearsolver.MPSolver;
import com.google.ortools.linearsolver.MPVariable;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondFreeLayerKey;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondGroupKey;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondObjectLoader;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.util.ModelUtils;
import lombok.extern.slf4j.Slf4j;

import java.util.*;

/**
 * Stacking Bond MIP 变量构建（MPSolver API，对应 Litho engine/cp/ModelVariables）
 *
 * <pre>
 * X_ikj  : lot i 的 group k 分配给机台 j        → xVars["lotId,groupId,eqpId"]  Bool
 * Y_ilj  : lot i 的 free layer l 分配给机台 j    → yVars["lotId,layerId,eqpId"]  Bool
 * L_ijt  : lot i 在 day t 在机台 j 的负载         → lVars["lotId,eqpId,t"]       Int（稀疏：仅系数>0）
 * L_jt   : 机台 j 在 day t 的总负载              → lJtVars["eqpId,t"]            Int（稠密：全机台×全天）
 * 辅助    : o1Max/o1Min/peak/dayMax[t]/dayMin[t]                                Int [0, maxLoadBound]
 * </pre>
 */
@Slf4j
public class ModelVariables {

    static {
        Loader.loadNativeLibraries();
    }

    public final ModelIndex indexSet;
    public final StackingBondObjectLoader objectLoader;
    public final MPSolver solver;

    /** X_ikj：键 "lotId,groupId,eqpId" */
    public Map<String, MPVariable> xVars = new LinkedHashMap<>();

    /** Y_ilj：键 "lotId,layerId,eqpId" */
    public Map<String, MPVariable> yVars = new LinkedHashMap<>();

    /** L_ijt：键 "lotId,eqpId,t"（稀疏） */
    public Map<String, MPVariable> lVars = new LinkedHashMap<>();

    /** L_jt：键 "eqpId,t"（稠密） */
    public Map<String, MPVariable> lJtVars = new LinkedHashMap<>();

    /** O1 全线负载均衡辅助：o1Max / o1Min */
    public MPVariable o1Max;
    public MPVariable o1Min;

    /** O2 峰值负载辅助：peak */
    public MPVariable peak;

    /** O3 每日负载均衡辅助：dayMax[t] / dayMin[t] */
    public Map<Integer, MPVariable> dayMax = new TreeMap<>();
    public Map<Integer, MPVariable> dayMin = new TreeMap<>();

    /**
     * 构造变量构建器。
     *
     * @param indexSet     建模索引（机台集/group/freeLayer/天数/负载上界）
     * @param objectLoader 归一化后的入参装载器（候选机台、天片数）
     * @param solver       MPSolver 实例（变量注册到该求解器）
     */
    public ModelVariables(ModelIndex indexSet, StackingBondObjectLoader objectLoader, MPSolver solver) {
        this.indexSet = indexSet;
        this.objectLoader = objectLoader;
        this.solver = solver;
    }

    /** 构建全部建模变量（X/Y/L/LJ + 目标辅助变量） */
    public void buildVariables() {
        buildXVars();
        buildYVars();
        buildLVars();
        buildLJtVars();
        buildAuxVars();
        log.info("ModelVariables 构建完成: xVars={}, yVars={}, lVars={}, lJtVars={}",
                xVars.size(), yVars.size(), lVars.size(), lJtVars.size());
    }

    /**
     * 构建 X_ikj：lot i 的 group k 分配给机台 j 的 0-1 决策变量。
     * 仅"未绑 group × 候选机台"创建；已绑 group 候选已收缩为 [boundEqp]，
     * 创建唯一变量并直接加约束固定 X=1（设计文档约束 4：已绑约束）。
     */
    private void buildXVars() {
        for (StackingBondGroupKey key : indexSet.groups) {
            List<String> candidates = objectLoader.groupCandidates.get(key);
            boolean bound = objectLoader.groupInputs.get(key).getBoundEqp() != null
                    && !objectLoader.groupInputs.get(key).getBoundEqp().isEmpty();
            for (String eqp : candidates) {
                String varName = ModelUtils.varName("X", List.of(key.lotId(), key.groupId(), eqp));
                MPVariable v = solver.makeBoolVar(varName);
                xVars.put(ModelUtils.varNameFormat(List.of(key.lotId(), key.groupId(), eqp)), v);
                if (bound) {
                    // 已绑约束（设计文档约束 4）：唯一候选直接固定 X=1
                    MPConstraint fix = solver.makeConstraint(1, 1, "fix-" + varName);
                    fix.setCoefficient(v, 1);
                }
            }
        }
    }

    /** 构建 Y_ilj：lot i 的 free layer l 分配给机台 j 的 0-1 决策变量（free layer × 候选机台） */
    private void buildYVars() {
        for (StackingBondFreeLayerKey key : indexSet.freeLayers) {
            for (String eqp : objectLoader.freeLayerCandidates.get(key)) {
                String varName = ModelUtils.varName("Y", List.of(key.lotId(), key.layerId(), eqp));
                MPVariable v = solver.makeBoolVar(varName);
                yVars.put(ModelUtils.varNameFormat(List.of(key.lotId(), key.layerId(), eqp)), v);
            }
        }
    }

    /**
     * 构建 L_ijt：lot i 在 day t 在机台 j 的负载辅助变量（整数，域 [0, maxLoadBound]）。
     * 稀疏构建：仅当某 lot 在某机台某天有正片数贡献（group 或 free layer 的 dayWafer）时创建，
     * 键为 "lotId,eqpId,t"（同一 lot 多个段对同一 (j,t) 的贡献合并到同一变量）。
     */
    private void buildLVars() {
        // 稀疏：仅当某 lot 在某机台某天有正片数贡献时创建
        Set<String> keys = new LinkedHashSet<>();
        for (Map.Entry<StackingBondGroupKey, Map<Integer, Integer>> e : objectLoader.groupDayWafer.entrySet()) {
            StackingBondGroupKey gk = e.getKey();
            for (String eqp : objectLoader.groupCandidates.get(gk)) {
                for (int t : e.getValue().keySet()) {
                    keys.add(ModelUtils.varNameFormat(List.of(gk.lotId(), eqp, String.valueOf(t))));
                }
            }
        }
        for (Map.Entry<StackingBondFreeLayerKey, Map<Integer, Integer>> e : objectLoader.freeLayerDayWafer.entrySet()) {
            StackingBondFreeLayerKey fk = e.getKey();
            for (String eqp : objectLoader.freeLayerCandidates.get(fk)) {
                for (int t : e.getValue().keySet()) {
                    keys.add(ModelUtils.varNameFormat(List.of(fk.lotId(), eqp, String.valueOf(t))));
                }
            }
        }
        for (String key : keys) {
            MPVariable v = solver.makeIntVar(0, indexSet.maxLoadBound, "L-" + key);
            lVars.put(key, v);
        }
    }

    /**
     * 构建 L_jt：机台 j 在 day t 的总负载辅助变量。
     * 稠密构建：全机台 × 全天（空闲机台以 0 负载参与目标的 max/min 均衡计算）。
     */
    private void buildLJtVars() {
        for (String eqp : indexSet.eqpIds) {
            for (int t : indexSet.days) {
                String key = ModelUtils.varNameFormat(List.of(eqp, String.valueOf(t)));
                lJtVars.put(key, solver.makeIntVar(0, indexSet.maxLoadBound, "LJ-" + key));
            }
        }
    }

    /**
     * 构建目标线性化辅助变量（域 [0, maxLoadBound]）：
     * o1Max/o1Min（O1 全线负载极差）、peak（O2 峰值负载）、
     * dayMax[t]/dayMin[t]（O3 每日负载极差）。
     */
    private void buildAuxVars() {
        o1Max = solver.makeIntVar(0, indexSet.maxLoadBound, "o1Max");
        o1Min = solver.makeIntVar(0, indexSet.maxLoadBound, "o1Min");
        peak = solver.makeIntVar(0, indexSet.maxLoadBound, "peak");
        for (int t : indexSet.days) {
            dayMax.put(t, solver.makeIntVar(0, indexSet.maxLoadBound, "dayMax-" + t));
            dayMin.put(t, solver.makeIntVar(0, indexSet.maxLoadBound, "dayMin-" + t));
        }
    }
}
