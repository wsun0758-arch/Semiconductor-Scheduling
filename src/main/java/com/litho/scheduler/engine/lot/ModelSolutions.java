package com.litho.scheduler.engine.lot;

import com.google.ortools.sat.CpSolver;
import com.litho.scheduler.domain.*;
import com.litho.scheduler.engine.cp.*;
import com.litho.scheduler.port.ObjectLoader;
import com.litho.scheduler.util.*;
import java.util.*;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class ModelSolutions {

    private final ObjectLoader objectLoader;
    private final CpSolver solver;
    private final ModelVariables vars;
    private final ModelIndex indexSet;

    public ModelSolutions(
        ObjectLoader objectLoader,
        CpSolver solver,
        ModelVariables vars,
        ModelIndex indexSet
    ) {
        this.objectLoader = objectLoader;
        this.solver = solver;
        this.vars = vars;
        this.indexSet = indexSet;
    }

    public void interpretSolutions() {
        interpretLotFlow();
        processMachineAssignedTasks();
        processReticleAssignedTasks();
        logSolutionStats();
    }

    private void interpretLotFlow() {
        List<String[]> toUpdateTask = new ArrayList<>();
        for (var entry : indexSet.tasks.entrySet()) {
            String taskId = entry.getKey();
            Step task = entry.getValue();
            if (task.getLotId() == null || !indexSet.lotList.contains(task.getLotId())) continue;
            task.setStartTime((int) solver.value(vars.start.get(taskId)));
            task.setEndTime((int) solver.value(vars.end.get(taskId)));
            if (task.getStartTime() >= objectLoader.planAhead) {
                terminateLotTaskStep(task);
                toUpdateTask.add(new String[] { taskId, task.getLotId() });
                continue;
            }
            prepareMachineRelatedInfo(taskId, task);
            prepareReticleRelatedInfo(task);
            Equipment machine = objectLoader.machines.get(task.getAssignMachine());
            if (machine != null) {
                int[] times = machine.getProcessTime(task, false);
                task.setPreTime(times[1]);
                task.setPitchTime(times[2]);
            }
            if (objectLoader.lots.containsKey(task.getLotId())) objectLoader.lots
                .get(task.getLotId())
                .setAddedToQtCheck(true);
        }
        for (String[] pair : toUpdateTask) {
            String taskId = pair[0],
                lotId = pair[1];
            Lot lot = objectLoader.lots.get(lotId);
            if (lot.getLotFlow() == null || lot.getLotFlow().isEmpty()) indexSet.updateIndex(taskId, lotId);
            else indexSet.updateIndex(taskId, null);
        }
    }

    private void prepareMachineRelatedInfo(String taskId, Step task) {
        if (task.getEqpList() != null) for (String machineId : task.getEqpList().keySet()) {
            String key = ModelUtils.varNameFormat(List.of(taskId, machineId));
            if (!vars.assignment.containsKey(key)) continue;
            if (solver.value(vars.assignment.get(key)) > 0) {
                task.setAssignMachine(machineId);
                task.setEqpList(Map.of(machineId, task.getEqpList().get(machineId)));
                Equipment machine = objectLoader.machines.get(machineId);
                if (machine.getAllAssignedTasks() == null) machine.setAllAssignedTasks(new ArrayList<>());
                machine.getAllAssignedTasks().add(task);
            }
        }
    }

    private void terminateLotTaskStep(Step task) {
        String lotId = task.getLotId();
        try {
            int stepAbsSeq = (int) Math.floor(Double.parseDouble(task.getStepAbsSeq()));
            Lot lot = objectLoader.lots.get(lotId);
            ModelUtils.cleanUpFlow(lot, stepAbsSeq, objectLoader);
        } catch (RuntimeException e) {
            log.error(
                "lot/ModelSolutions.terminateLotTaskStep 终止任务失败: lotId={}, stepAbsSeq={}, 异常: {}",
                lotId,
                task.getStepAbsSeq(),
                e.getMessage(),
                e
            );
            throw e;
        }
    }

    private void prepareReticleRelatedInfo(Step task) {
        if (!ComUtils.isNullNaN(task.getReticleId())) {
            try {
                Reticle reticle = objectLoader.reticles.get(task.getReticleId());
                if (reticle.getReticleServedTasks() == null) reticle.setReticleServedTasks(
                    new ArrayList<>(List.of(task))
                );
                else reticle.getReticleServedTasks().add(task);
            } catch (RuntimeException e) {
                log.error(
                    "lot/ModelSolutions.prepareReticleRelatedInfo 准备 reticle 任务失败: reticleId={}, 异常: {}",
                    task.getReticleId(),
                    e.getMessage(),
                    e
                );
                throw e;
            }
        }
    }

    public void processMachineAssignedTasks() {
        for (Equipment machine : objectLoader.machines.values()) {
            machine.orderTaskFlow();
            machine.setMachineUtility(objectLoader.planAhead);
            machine.setBarcPullLotUtility();
            machine.fixTaskAsDownTimeInterval();
        }
    }

    public void processReticleAssignedTasks() {
        for (Reticle reticle : objectLoader.reticles.values()) reticle.sortReticleServedTasks();
    }

    private void logSolutionStats() {
        long makeSpan = vars.makeSpan == null ? 0 : solver.value(vars.makeSpan);
        long sumMakeSpanMachine = 0;
        for (var v : vars.makeSpanMachine.values()) sumMakeSpanMachine += solver.value(v);
        long sumEndTime = 0;
        for (var v : vars.end.values()) sumEndTime += solver.value(v);
        log.info("Overall Objective | MAKESPAN: " + makeSpan);
        log.info("EQP_SUM_MAKESPAN: " + sumMakeSpanMachine);
        log.info("SUM_ENDTIME: " + sumEndTime);
    }
}
