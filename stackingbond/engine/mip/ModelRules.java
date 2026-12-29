package com.pxsemi.fso.algorithm.scheduling.stackingbond.engine.mip;

import com.google.ortools.linearsolver.MPConstraint;
import com.google.ortools.linearsolver.MPSolver;
import com.google.ortools.linearsolver.MPVariable;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondFreeLayerKey;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondGroupKey;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondObjectLoader;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.util.ModelUtils;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;

/**
 * Stacking Bond MIP 约束（对应 Litho engine/cp/ModelRules）
 *
 * <pre>
 * 1. Stacking Bond 唯一性：Σ_j X_ikj = 1（已绑 group 在 ModelVariables 中固定 X=1，即设计文档约束 4）
 * 2. Free Layer 唯一性：Σ_j Y_ilj = 1
 * 3. 负载定义（纯线性）：
 *      L_ijt = Σ_k WaferCount_ikmt·X_ikj + Σ_l WaferCount_ilt·Y_ilj
 *      L_jt  = Σ_i L_ijt
 * </pre>
 */
@Slf4j
public class ModelRules {

    public final ModelIndex indexSet;
    public final ModelVariables vars;
    public final MPSolver solver;
    public final StackingBondObjectLoader objectLoader;

    /**
     * 构造约束构建器。
     *
     * @param indexSet     建模索引
     * @param vars         已构建的变量集
     * @param solver       MPSolver 实例（约束注册到该求解器）
     * @param objectLoader 入参装载器（候选机台、天片数）
     */
    public ModelRules(ModelIndex indexSet, ModelVariables vars, MPSolver solver,
                      StackingBondObjectLoader objectLoader) {
        this.indexSet = indexSet;
        this.vars = vars;
        this.solver = solver;
        this.objectLoader = objectLoader;
    }

    /**
     * 约束① Stacking Bond 唯一性：Σ_j X_ikj = 1（每个未绑 group 必须且只能分配一台机台）。
     * 已绑 group 已在 ModelVariables.buildXVars 固定 X=1，此处跳过。
     */
    public void oneGroupExactlyOneEqp() {
        for (StackingBondGroupKey key : indexSet.groups) {
            boolean bound = objectLoader.groupInputs.get(key).getBoundEqp() != null
                    && !objectLoader.groupInputs.get(key).getBoundEqp().isEmpty();
            if (bound) {
                continue; // 已绑 group 已在 ModelVariables 固定 X=1
            }
            MPConstraint c = solver.makeConstraint(1, 1, "oneGroup-" + key.lotId() + "-" + key.groupId());
            for (String eqp : objectLoader.groupCandidates.get(key)) {
                c.setCoefficient(vars.xVars.get(ModelUtils.varNameFormat(List.of(key.lotId(), key.groupId(), eqp))), 1);
            }
        }
    }

    /** 约束② Free Layer 唯一性：Σ_j Y_ilj = 1（每个 free layer 必须且只能分配一台机台） */
    public void oneFreeLayerExactlyOneEqp() {
        for (StackingBondFreeLayerKey key : indexSet.freeLayers) {
            MPConstraint c = solver.makeConstraint(1, 1, "oneFreeLayer-" + key.lotId() + "-" + key.layerId());
            for (String eqp : objectLoader.freeLayerCandidates.get(key)) {
                c.setCoefficient(vars.yVars.get(ModelUtils.varNameFormat(List.of(key.lotId(), key.layerId(), eqp))), 1);
            }
        }
    }

    /**
     * 负载定义（设计文档 Step 2，纯线性等式，无大 M）：
     * <pre>
     * L_ijt = Σ_k WaferCount_ikmt·X_ikj + Σ_l WaferCount_ilt·Y_ilj   （稀疏 (i,j,t)）
     * L_jt  = Σ_i L_ijt                                              （稠密，无贡献固定为 0）
     * </pre>
     * 第一步按 (lotId, eqpId, t) 聚合各 group/free layer 的 X/Y 系数，
     * 第二步为每个 L_jt 建等式；无贡献的 (j,t) 加 L_jt=0 防变量游离。
     */
    public void loadDefinition() {
        // L_ijt = Σ WaferCount·X + Σ WaferCount·Y，按 (lotId, eqpId, t) 聚合系数
        Map<String, Map<MPVariable, Double>> lTerms = new java.util.LinkedHashMap<>();

        for (Map.Entry<StackingBondGroupKey, Map<Integer, Integer>> e : objectLoader.groupDayWafer.entrySet()) {
            StackingBondGroupKey gk = e.getKey();
            String lotId = gk.lotId();
            for (String eqp : objectLoader.groupCandidates.get(gk)) {
                MPVariable x = vars.xVars.get(ModelUtils.varNameFormat(List.of(lotId, gk.groupId(), eqp)));
                for (Map.Entry<Integer, Integer> dayEntry : e.getValue().entrySet()) {
                    String lKey = ModelUtils.varNameFormat(List.of(lotId, eqp, String.valueOf(dayEntry.getKey())));
                    lTerms.computeIfAbsent(lKey, k -> new java.util.LinkedHashMap<>())
                            .merge(x, (double) dayEntry.getValue(), (a, b) -> Double.valueOf(a.doubleValue() + b.doubleValue()));
                }
            }
        }
        for (Map.Entry<StackingBondFreeLayerKey, Map<Integer, Integer>> e : objectLoader.freeLayerDayWafer.entrySet()) {
            StackingBondFreeLayerKey fk = e.getKey();
            String lotId = fk.lotId();
            for (String eqp : objectLoader.freeLayerCandidates.get(fk)) {
                MPVariable y = vars.yVars.get(ModelUtils.varNameFormat(List.of(lotId, fk.layerId(), eqp)));
                for (Map.Entry<Integer, Integer> dayEntry : e.getValue().entrySet()) {
                    String lKey = ModelUtils.varNameFormat(List.of(lotId, eqp, String.valueOf(dayEntry.getKey())));
                    lTerms.computeIfAbsent(lKey, k -> new java.util.LinkedHashMap<>())
                            .merge(y, (double) dayEntry.getValue(), (a, b) -> Double.valueOf(a.doubleValue() + b.doubleValue()));
                }
            }
        }

        for (Map.Entry<String, Map<MPVariable, Double>> e : lTerms.entrySet()) {
            MPVariable lVar = vars.lVars.get(e.getKey());
            MPConstraint c = solver.makeConstraint(0, 0, "L-" + e.getKey());
            c.setCoefficient(lVar, 1);
            for (Map.Entry<MPVariable, Double> term : e.getValue().entrySet()) {
                c.setCoefficient(term.getKey(), -term.getValue());
            }
        }

        // L_jt = Σ_i L_ijt（无贡献的 (j,t) 固定为 0，防变量游离）
        Map<String, List<String>> lotKeysByJt = new java.util.LinkedHashMap<>();
        for (String lKey : vars.lVars.keySet()) {
            String[] parts = ModelUtils.varNameReformat(lKey);
            // lKey: lotId,eqpId,t
            lotKeysByJt.computeIfAbsent(parts[1] + "," + parts[2], k -> new java.util.ArrayList<>()).add(lKey);
        }
        for (String eqp : indexSet.eqpIds) {
            for (int t : indexSet.days) {
                String jtKey = ModelUtils.varNameFormat(List.of(eqp, String.valueOf(t)));
                MPVariable lJt = vars.lJtVars.get(jtKey);
                MPConstraint c = solver.makeConstraint(0, 0, "LJ-" + jtKey);
                c.setCoefficient(lJt, 1);
                List<String> contributors = lotKeysByJt.get(jtKey);
                if (contributors == null || contributors.isEmpty()) {
                    // 无贡献 → L_jt = 0
                    continue;
                }
                for (String lKey : contributors) {
                    c.setCoefficient(vars.lVars.get(lKey), -1);
                }
            }
        }
    }
}

