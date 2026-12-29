package com.pxsemi.fso.algorithm.scheduling.stackingbond.engine.mip;

import com.google.ortools.linearsolver.MPConstraint;
import com.google.ortools.linearsolver.MPSolver;
import com.google.ortools.linearsolver.MPVariable;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondObjectLoader;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.util.ModelUtils;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * Stacking Bond MIP 目标（对应 Litho engine/cp/ModelObjectives）
 *
 * <pre>
 * O1 全线负载均衡：min (max_j Σ_t L_jt − min_j Σ_t L_jt)
 * O2 峰值负载    ：min max_{j,t} L_jt
 * O3 每日负载均衡：min Σ_t (max_j L_jt − min_j L_jt)
 * </pre>
 * <p>MPSolver 的 objective 可反复修改（objective().clear() 后重设系数），
 * 配合 {@link #o1UpperBoundConstraint}/{@link #o2UpperBoundConstraint} 实现三轮 lexicographic 求解。</p>
 */
@Slf4j
public class ModelObjectives {

    public final ModelIndex indexSet;
    public final ModelVariables vars;
    public final MPSolver solver;
    public final StackingBondObjectLoader objectLoader;

    /**
     * 构造目标构建器。
     *
     * @param indexSet     建模索引（机台集/天数）
     * @param vars         已构建的变量集（含目标辅助变量）
     * @param solver       MPSolver 实例（目标与辅助约束注册到该求解器）
     * @param objectLoader 入参装载器
     */
    public ModelObjectives(ModelIndex indexSet, ModelVariables vars, MPSolver solver,
                           StackingBondObjectLoader objectLoader) {
        this.indexSet = indexSet;
        this.vars = vars;
        this.solver = solver;
        this.objectLoader = objectLoader;
    }

    /**
     * 一次性构建 min/max 线性化辅助约束：
     * <pre>
     * o1Max ≥ Σ_t L_jt ∀j；o1Min ≤ Σ_t L_jt ∀j
     * peak ≥ L_jt ∀(j,t)
     * dayMax[t] ≥ L_jt ∀j；dayMin[t] ≤ L_jt ∀j
     * </pre>
     */
    public void buildObjectiveAux() {
        // o1Max ≥ totalLoad_j / o1Min ≤ totalLoad_j
        for (String eqp : indexSet.eqpIds) {
            MPConstraint cMax = solver.makeConstraint(0, Double.POSITIVE_INFINITY, "o1Max-" + eqp);
            cMax.setCoefficient(vars.o1Max, 1);
            MPConstraint cMin = solver.makeConstraint(Double.NEGATIVE_INFINITY, 0, "o1Min-" + eqp);
            cMin.setCoefficient(vars.o1Min, 1);
            for (int t : indexSet.days) {
                MPVariable lJt = vars.lJtVars.get(ModelUtils.varNameFormat(List.of(eqp, String.valueOf(t))));
                cMax.setCoefficient(lJt, -1);
                cMin.setCoefficient(lJt, -1);
            }
        }
        // peak ≥ L_jt / dayMax[t] ≥ L_jt / dayMin[t] ≤ L_jt
        for (String eqp : indexSet.eqpIds) {
            for (int t : indexSet.days) {
                MPVariable lJt = vars.lJtVars.get(ModelUtils.varNameFormat(List.of(eqp, String.valueOf(t))));
                MPConstraint cPeak = solver.makeConstraint(0, Double.POSITIVE_INFINITY, "peak-" + eqp + "-" + t);
                cPeak.setCoefficient(vars.peak, 1);
                cPeak.setCoefficient(lJt, -1);
                MPConstraint cDayMax = solver.makeConstraint(0, Double.POSITIVE_INFINITY, "dayMax-" + eqp + "-" + t);
                cDayMax.setCoefficient(vars.dayMax.get(t), 1);
                cDayMax.setCoefficient(lJt, -1);
                MPConstraint cDayMin = solver.makeConstraint(Double.NEGATIVE_INFINITY, 0, "dayMin-" + eqp + "-" + t);
                cDayMin.setCoefficient(vars.dayMin.get(t), 1);
                cDayMin.setCoefficient(lJt, -1);
            }
        }
    }

    /** Round 1：min O1 = (o1Max − o1Min) */
    public void objOverallBalance() {
        solver.objective().clear();
        solver.objective().setMinimization();
        solver.objective().setCoefficient(vars.o1Max, 1);
        solver.objective().setCoefficient(vars.o1Min, -1);
    }

    /** Round 2：min O2 = peak */
    public void objPeakLoad() {
        solver.objective().clear();
        solver.objective().setMinimization();
        solver.objective().setCoefficient(vars.peak, 1);
    }

    /** Round 3：min O3 = Σ_t (dayMax[t] − dayMin[t]) */
    public void objDailyBalance() {
        solver.objective().clear();
        solver.objective().setMinimization();
        for (int t : indexSet.days) {
            solver.objective().setCoefficient(vars.dayMax.get(t), 1);
            solver.objective().setCoefficient(vars.dayMin.get(t), -1);
        }
    }

    /** O1 上界约束（Round 1 最优值固定）：(o1Max − o1Min) ≤ ub */
    public MPConstraint o1UpperBoundConstraint(double ub) {
        MPConstraint c = solver.makeConstraint(Double.NEGATIVE_INFINITY, ub, "o1UpperBound");
        c.setCoefficient(vars.o1Max, 1);
        c.setCoefficient(vars.o1Min, -1);
        return c;
    }

    /** O2 上界约束（Round 2 最优值固定）：peak ≤ ub */
    public MPConstraint o2UpperBoundConstraint(double ub) {
        MPConstraint c = solver.makeConstraint(Double.NEGATIVE_INFINITY, ub, "o2UpperBound");
        c.setCoefficient(vars.peak, 1);
        return c;
    }
}
