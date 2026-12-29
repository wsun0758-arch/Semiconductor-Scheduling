package com.litho.scheduler.engine.lot;

import com.litho.scheduler.domain.Step;
import com.litho.scheduler.engine.cp.CpModelBase;
import com.litho.scheduler.engine.cp.ModelObjectives;
import com.litho.scheduler.port.ObjectLoader;
import com.litho.scheduler.util.*;
import java.util.*;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class LotSchedulerEngine extends CpModelBase {

    public static final boolean POST_OPTIMISE_ON = true;

    public LotSchedulerEngine(
        ObjectLoader objectLoader,
        double solveTimeLimit,
        Set<String> lotList,
        Map<String, Step> preTasks
    ) {
        super(objectLoader, solveTimeLimit, false, lotList, preTasks);
    }

    public boolean run() {
        if (objectLoader.lots.isEmpty()) return false;
        log.info("Start write check model");
        setIndexer();
        if (indexer.lots.isEmpty()) {
            log.info("No lots");
            return true;
        }
        setVariables();
        setRules();
        setCustomRules();
        setObjectives();
        log.info("Start check solving");
        boolean isSolved = solve();
        if (POST_OPTIMISE_ON && isSolved) {
            addHint(solver);
            addHintTotalMakeSpan(solver);
            objectiveEngine.objTotalEndTime();
            isSolved = solve();
        }
        if (isSolved) {
            ModelSolutions modelSolutions = new ModelSolutions(objectLoader, solver, variables, indexer);
            modelSolutions.interpretSolutions();
        } else {
            log.error(String.valueOf(lotList));
            try {
                model.exportToFile("infeasible_cp_model.txt");
            } catch (RuntimeException e) {
                log.error(
                    "LotSchedulerEngine.run 导出 infeasible_cp_model.txt 失败: 异常: {}",
                    e.getMessage(),
                    e
                );
                throw e;
            }
        }
        return isSolved;
    }

    protected void setCustomRules() {
        ruleEngine.qtRule(true);
    }

    @Override
    public void setObjectives() {
        objectiveEngine = new ModelObjectives(indexer, variables, model, objectLoader);
        objectiveEngine.objTotalMakeSpan();
    }
}
