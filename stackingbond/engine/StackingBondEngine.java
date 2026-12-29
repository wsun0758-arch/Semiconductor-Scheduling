package com.pxsemi.fso.algorithm.scheduling.stackingbond.engine;

import com.google.ortools.Loader;
import com.google.ortools.linearsolver.MPSolver;
import com.google.ortools.linearsolver.MPVariable;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.common.StackingBondConfig;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.engine.mip.ModelIndex;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.engine.mip.ModelObjectives;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.engine.mip.ModelRules;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.engine.mip.ModelVariables;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondInputData;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.port.StackingBondObjectLoader;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stacking Bond MIP 引擎主管线（对应 Litho LotSchedulerEngine，但基于 MPSolver 自建）
 *
 * <p>三轮 lexicographic 求解（O1 全线负载 → O2 峰值负载 → O3 每日负载）：
 * 同一 MPSolver 增量改目标 + 加上界约束后反复 solve()；每轮新建时间预算；
 * 第 2/3 轮失败回退保留上一轮解继续解释落库，不中断整体流程。</p>
 */
@Slf4j
public class StackingBondEngine {

    static {
        Loader.loadNativeLibraries();
    }

    public final StackingBondObjectLoader objectLoader;
    public MPSolver solver;
    public ModelIndex indexer;
    public ModelVariables variables;
    public ModelRules ruleEngine;
    public ModelObjectives objectiveEngine;

    /** 最近一次成功求解的变量值快照（失败轮不清空，保证解释始终用有效解） */
    public Map<MPVariable, Double> lastSolution = new LinkedHashMap<>();

    private final long deadlineNanos;

    /**
     * 构造引擎。
     *
     * @param objectLoader 归一化后的入参装载器
     */
    public StackingBondEngine(StackingBondObjectLoader objectLoader) {
        this.objectLoader = objectLoader;
        this.deadlineNanos = System.nanoTime()
                + StackingBondConfig.STACKING_BOND_TOTAL_TIME_LIMITS * 1_000_000_000L;
    }

    /**
     * 引擎主管线：建求解器 → 四件套建模 → 三轮 lexicographic 求解 → 解解释。
     * <p>求解器后端不可用或 Round1 失败时置 input.status=FAILED 并返回 false；
     * 第 2/3 轮失败回退保留上一轮解（快照），不中断整体流程。</p>
     *
     * @return true=成功（含空集短路）；false=Round1 失败/后端不可用
     */
    public boolean run() {
        MPSolver mpsolver = createSolver();
        if (mpsolver == null) {
            log.error("StackingBond MIP 求解器后端均不可用: {} / CBC",
                    StackingBondConfig.STACKING_BOND_SOLVER);
            objectLoader.input.setStatus(StackingBondInputData.STATUS_FAILED);
            return false;
        }
        this.solver = mpsolver;
        this.setIndexer();
        if (this.indexer.groups.isEmpty() && this.indexer.freeLayers.isEmpty()) {
            log.info("StackingBond 无待决策 group / free layer，跳过求解");
            return true;
        }
        this.setVariables();
        this.setRules();
        this.setObjectives();
        this.objectiveEngine.buildObjectiveAux();

        // Round 1: O1 全线负载均衡
        this.objectiveEngine.objOverallBalance();
        if (!solveRound("round1(O1 全线负载均衡)")) {
            objectLoader.input.setStatus(StackingBondInputData.STATUS_FAILED);
            return false;
        }
        double o1Star = Math.round(this.solver.objective().value());
        this.objectiveEngine.o1UpperBoundConstraint(o1Star);

        // Round 2: O2 峰值负载
        this.objectiveEngine.objPeakLoad();
        if (!solveRound("round2(O2 峰值负载)")) {
            log.error("round2 求解失败（理论上不可能，前轮 incumbent 满足上界），回退保留 round1 解");
        } else {
            double o2Star = Math.round(this.solver.objective().value());
            this.objectiveEngine.o2UpperBoundConstraint(o2Star);

            // Round 3: O3 每日负载均衡
            this.objectiveEngine.objDailyBalance();
            if (!solveRound("round3(O3 每日负载均衡)")) {
                log.error("round3 求解失败（理论上不可能），回退保留 round2 解");
            }
        }

        new ModelSolutions(objectLoader, variables, indexer).interpretSolutions();
        return true;
    }

    /** 求解器创建：优先配置后端（默认 SCIP），不可用时降级 CBC，均不可用返回 null */
    private MPSolver createSolver() {
        String configured = StackingBondConfig.STACKING_BOND_SOLVER;
        MPSolver s = MPSolver.createSolver(configured);
        if (s == null && !"CBC".equalsIgnoreCase(configured)) {
            log.warn("StackingBond 求解器后端 {} 不可用，降级使用 CBC", configured);
            s = MPSolver.createSolver("CBC");
        }
        return s;
    }

    /** 索引构建：实例化 ModelIndex 并计算天数数组/负载上界 */
    public void setIndexer() {
        this.indexer = new ModelIndex(this.objectLoader);
        this.indexer.buildIndex();
    }

    /** 变量构建：实例化 ModelVariables 并注册 X/Y/L/LJ 与目标辅助变量 */
    public void setVariables() {
        this.variables = new ModelVariables(this.indexer, this.objectLoader, this.solver);
        this.variables.buildVariables();
    }

    /** 约束构建：实例化 ModelRules 并注册唯一性/负载定义约束 */
    public void setRules() {
        this.ruleEngine = new ModelRules(this.indexer, this.variables, this.solver, this.objectLoader);
        this.ruleEngine.oneGroupExactlyOneEqp();
        this.ruleEngine.oneFreeLayerExactlyOneEqp();
        this.ruleEngine.loadDefinition();
    }

    /** 目标构建：实例化 ModelObjectives（目标表达式由三轮求解按需设置） */
    public void setObjectives() {
        this.objectiveEngine = new ModelObjectives(this.indexer, this.variables, this.solver, this.objectLoader);
    }

    /**
     * 单轮求解：剩余预算 = min(单轮上限, 总预算剩余)；成功后快照变量值。
     */
    private boolean solveRound(String roundName) {
        int budgetSec = remainingBudgetSeconds();
        if (budgetSec <= 0) {
            log.warn("StackingBond 总时间预算耗尽，跳过 {}（保留上一轮解）", roundName);
            return false;
        }
        int timeLimitSec = Math.min(StackingBondConfig.STACKING_BOND_TIME_LIMITS, budgetSec);
        this.solver.setTimeLimit(timeLimitSec * 1000L);
        try {
            MPSolver.ResultStatus status = this.solver.solve();
            if (status == MPSolver.ResultStatus.OPTIMAL || status == MPSolver.ResultStatus.FEASIBLE) {
                if (status == MPSolver.ResultStatus.FEASIBLE) {
                    log.warn("{} 仅 FEASIBLE（超时未证最优），上界取 incumbent 值 {}",
                            roundName, this.solver.objective().value());
                }
                snapshotSolution();
                log.info("{} 求解成功, status={}, objective={}",
                        roundName, status, this.solver.objective().value());
                return true;
            }
            log.error("{} 求解失败, status={}", roundName, status);
            return false;
        } catch (RuntimeException e) {
            log.error("{} 求解异常: {}", roundName, e.getMessage(), e);
            return false;
        }
    }

    /** 快照当前求解器的变量值（失败轮不清空，解释始终用最近成功解） */
    private void snapshotSolution() {
        this.lastSolution = new LinkedHashMap<>();
        for (MPVariable var : this.solver.variables()) {
            this.lastSolution.put(var, var.solutionValue());
        }
    }

    /** 剩余总时间预算（秒）：deadline 距当前时间，耗尽返回 0（剩余轮跳过） */
    private int remainingBudgetSeconds() {
        long remainNanos = this.deadlineNanos - System.nanoTime();
        if (remainNanos <= 0) {
            return 0;
        }
        return (int) Math.min(Integer.MAX_VALUE, remainNanos / 1_000_000_000L);
    }
}
