package com.litho.scheduler.engine.cp;

import com.google.ortools.sat.*;
import com.litho.scheduler.common.ErrorCodeEnum;
import com.litho.scheduler.domain.Step;
import com.litho.scheduler.port.ObjectLoader;
import com.litho.scheduler.util.*;
import java.util.*;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class CpModelBase {

    protected final ObjectLoader objectLoader;
    protected final boolean qtCheck;
    protected final Set<String> lotList;
    protected final Map<String, Step> preTasks;
    protected final double solveTimeLimit;
    public CpModel model;
    public ModelIndex indexer;
    public ModelVariables variables;
    public ModelRules ruleEngine;
    public ModelObjectives objectiveEngine;
    public double objValue;
    public CpSolver solver;

    public CpModelBase(
        ObjectLoader objectLoader,
        double solveTimeLimit,
        boolean qtCheck,
        Set<String> lotList,
        Map<String, Step> preTasks
    ) {
        this.objectLoader = objectLoader;
        this.qtCheck = qtCheck;
        this.lotList = lotList;
        this.preTasks = preTasks;
        this.solveTimeLimit = solveTimeLimit;
        model = new CpModel();
        objValue = 0;
    }

    public void setIndexer() {
        indexer = new ModelIndex(objectLoader, qtCheck, lotList, preTasks);
        indexer.buildIndex();
    }

    public void setVariables() {
        variables = new ModelVariables(indexer, objectLoader, model);
        variables.buildVariables(0);
    }

    public void addHint(CpSolver solver) {
        try {
            for (BoolVar var : variables.assignment.values()) model.addEquality(var, solver.value(var));
            for (IntVar var : variables.start.values()) model.addHint(var, solver.value(var));
            for (IntVar var : variables.end.values()) model.addHint(var, solver.value(var));
            for (IntVar var : variables.duration.values()) model.addHint(var, solver.value(var));
        } catch (RuntimeException e) {
            log.error("CpModelBase.addHint 读取/写入求解器变量失败: 异常: {}", e.getMessage(), e);
            throw e;
        }
    }

    public void addHintTotalMakeSpan(CpSolver solver) {
        try {
            model.addLessOrEqual(variables.makeSpan, solver.value(variables.makeSpan));
            for (IntVar var : variables.makeSpanMachine.values())
                model.addLessOrEqual(var, solver.value(var));
        } catch (RuntimeException e) {
            log.error(
                "CpModelBase.addHintTotalMakeSpan 读取/写入求解器变量失败: 异常: {}",
                e.getMessage(),
                e
            );
            throw e;
        }
    }

    public void setRules() {
        ruleEngine = new ModelRules(indexer, variables, model, objectLoader);
        ruleEngine.oneTaskExactlyOneMachine();
        ruleEngine.taskPrecedencesMachine();
        ruleEngine.lotFlowSequence();
        ruleEngine.machineNonOverlap();
        ruleEngine.reticleNonOverlap();
        ruleEngine.markLotRule();
        ruleEngine.fixReticleSeq();
        ruleEngine.reticleBufferTime();
    }

    public void setObjectives() {
        return;
    }

    public boolean solve() {
        solver = new CpSolver();
        solver.getParameters().setMaxTimeInSeconds(solveTimeLimit);
        solver.getParameters().setLogSearchProgress(ModelConfig.ENABLE_SOLVER_OUTPUT);
        boolean isSolved = true;
        try {
            CpSolverStatus status = solver.solve(model);
            if (status == CpSolverStatus.OPTIMAL) log.info("OPTIMAL");
            else if (status == CpSolverStatus.FEASIBLE) log.info("FEASIBLE");
            else if (status == CpSolverStatus.INFEASIBLE) {
                log.error(ErrorCodeEnum.CP_MODEL_SOLVING_ERROR + " INFEASIBLE");
                isSolved = false;
            } else {
                log.error(ErrorCodeEnum.CP_MODEL_SOLVING_ERROR + " UNKNOWN");
                isSolved = false;
            }
            log.info("Optimal Schedule Length: " + solver.objectiveValue());
            log.info("Statistics");
            log.info("  - conflicts: " + solver.numConflicts());
            log.info("  - branches : " + solver.numBranches());
            log.info("  - wall time: " + solver.wallTime() + " s");
            if (isSolved) objValue = solver.objectiveValue();
        } catch (RuntimeException e) {
            log.error(
                "CpModelBase.solve 求解器调用失败: solveTimeLimit={}, 异常: {}",
                solveTimeLimit,
                e.getMessage(),
                e
            );
            throw e;
        }
        // Inferred ending after PDF page 24.
        return isSolved;
    }
}
