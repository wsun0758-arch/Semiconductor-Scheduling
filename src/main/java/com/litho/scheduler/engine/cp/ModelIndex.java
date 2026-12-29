package com.litho.scheduler.engine.cp;

import com.litho.scheduler.domain.*;
import com.litho.scheduler.port.ObjectLoader;
import com.litho.scheduler.util.*;
import java.util.*;

public class ModelIndex {

    public final ObjectLoader objectLoader;
    public final Set<String> lotList;
    public final boolean qtCheck;
    public final Map<String, Step> preTasks;
    public List<String> taskIdx = new ArrayList<>(),
        lots = new ArrayList<>();
    public Map<String, Step> tasks = new LinkedHashMap<>();
    public Map<String, List<String>> reticleRequirements = new LinkedHashMap<>();

    public ModelIndex(
        ObjectLoader objectLoader,
        boolean qtCheck,
        Set<String> lotList,
        Map<String, Step> preTasks
    ) {
        this.objectLoader = objectLoader;
        this.lotList = lotList == null ? new LinkedHashSet<>() : lotList;
        this.qtCheck = qtCheck;
        this.preTasks = preTasks == null ? new LinkedHashMap<>() : preTasks;
    }

    public void buildIndex() {
        taskIdx = new ArrayList<>();
        lots = new ArrayList<>();
        tasks = new LinkedHashMap<>();
        for (Lot lot : objectLoader.lots.values()) buildTaskIdx(lot);
        preTasks.forEach((key, value) -> {
            taskIdx.add(key);
            tasks.put(key, value);
        });
        buildReticleRequirementsIdx();
    }

    private void buildTaskIdx(Lot lot) {
        if (!buildTaskIdxFilter(lot)) return;
        lots.add(lot.getLotId());
        if (lot.getLotFlow() != null) for (Step task : lot.getLotFlow().values()) {
            String idxName = ModelUtils.taskNameFormat(lot.getLotId(), task.getStepAbsSeq());
            taskIdx.add(idxName);
            tasks.put(idxName, task);
        }
    }

    private void buildReticleRequirementsIdx() {
        for (String i : taskIdx) {
            Step task = tasks.get(i);
            if (task == null || ComUtils.isNullNaN(task.getReticleId())) continue;
            reticleRequirements.computeIfAbsent(task.getReticleId(), k -> new ArrayList<>()).add(i);
        }
    }

    public void updateIndex(String removeTaskIdx, String removeLotId) {
        tasks.remove(removeTaskIdx);
        taskIdx.remove(removeTaskIdx);
        if (removeLotId != null && lots.contains(removeLotId)) {
            lots.remove(removeLotId);
            lotList.remove(removeLotId);
        }
    }

    private boolean buildTaskIdxFilter(Lot lot) {
        if (qtCheck && !lot.isAddedToQtCheck()) return false;
        if (!lotList.isEmpty() && !lotList.contains(lot.getLotId())) return false;
        return preTerminateSteps(lot);
    }

    private boolean preTerminateSteps(Lot lot) {
        String stopStep = null;
        if (lot.getLotFlow() != null) for (Step step : lot.getLotFlow().values()) {
            if (step.getEqpList() == null) continue;
            List<String> toRemoveEqp = new ArrayList<>();
            for (String eqp : step.getEqpList().keySet()) {
                Equipment machine = objectLoader.machines.get(eqp);
                if (machine == null) continue;
                if (
                    machine.getCurrentMakeSpan() >= objectLoader.planAhead ||
                    machine.getMachineUtility() >= 0.8
                ) toRemoveEqp.add(eqp);
            }
            if (
                toRemoveEqp.size() != step.getEqpList().size() || determineQtimeRelatedStopRun(lot, step)
            ) for (String eqp : toRemoveEqp) step.getEqpList().remove(eqp);
            if (step.getEqpList().isEmpty()) {
                objectLoader.unschedulerReason.put(
                    List.of(
                        lot.getLotId(),
                        (int) Math.floor(Double.parseDouble(strip(step.getStepAbsSeq())))
                    ),
                    LotStepReason.TIME_LIMIT_POSTPROCESS
                );
                stopStep = step.getStepAbsSeq();
                break;
            }
        }
        if (stopStep != null) ModelUtils.cleanUpFlow(
            lot,
            (int) Math.floor(Double.parseDouble(strip(stopStep))),
            objectLoader
        );
        return lot.getLotFlow() != null && !lot.getLotFlow().isEmpty();
    }

    private boolean determineQtimeRelatedStopRun(Lot lot, Step step) {
        return (
            lot.getLotQtimeTable() == null ||
            lot.getLotQtimeTable().isEmpty() ||
            stepInvolveInQtRule(lot, step)
        );
    }

    private boolean stepInvolveInQtRule(Lot lot, Step step) {
        int stepAbs = (int) Math.floor(Double.parseDouble(strip(step.getStepAbsSeq())));
        for (QueueTime qt : lot.getLotQtimeTable().values()) {
            if (qt.getMaxQtLimit() == null) continue;
            if (
                qt.getMaxQtLimit() >= objectLoader.planAhead &&
                (qt.getRemainingQt() == null || qt.getRemainingQt() >= objectLoader.planAhead)
            ) continue;
            if (qt.getStartStepAbsSeq() < stepAbs && stepAbs <= qt.getEndStepAbsSeq()) return false;
        }
        return true;
    }

    private static String strip(String s) {
        return s == null ? "0" : s.trim();
    }
}
