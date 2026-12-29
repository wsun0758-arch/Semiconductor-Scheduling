package com.litho.scheduler.engine.cp;

import com.google.ortools.sat.*;
import com.litho.scheduler.common.QtTypeEnum;
import com.litho.scheduler.domain.*;
import com.litho.scheduler.port.ObjectLoader;
import com.litho.scheduler.util.*;
import java.util.*;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class ModelRules {

    private final ModelIndex indexSet;
    private final ModelVariables vars;
    private final CpModel model;
    private final ObjectLoader objectLoader;

    public ModelRules(ModelIndex indexSet, ModelVariables vars, CpModel model, ObjectLoader objectLoader) {
        this.indexSet = indexSet;
        this.vars = vars;
        this.model = model;
        this.objectLoader = objectLoader;
    }

    public void oneTaskExactlyOneMachine() {
        for (String i : indexSet.taskIdx) {
            Step t = indexSet.tasks.get(i);
            if (t.getAssignMachine() != null || t.getEqpList() == null || t.getEqpList().isEmpty()) continue;
            List<LinearArgument> terms = new ArrayList<>();
            for (String k : t.getEqpList().keySet()) {
                String name = ModelUtils.varNameFormat(Arrays.asList(i, k));
                if (vars.assignment.containsKey(name)) terms.add(vars.assignment.get(name));
            }
            if (!terms.isEmpty()) model.addEquality(LinearExpr.sum(terms.toArray(new LinearArgument[0])), 1);
        }
    }

    public void taskPrecedencesMachine() {
        log.info("precedence var数量 " + vars.precedence.size());
        try {
            for (String key : vars.precedence.keySet()) {
                String[] pair = ModelUtils.varNameReformat(key);
                if (
                    indexSet.tasks.get(pair[0]).getStartTime() != -1 &&
                    indexSet.tasks.get(pair[2]).getStartTime() != -1
                ) continue;
                addPrecedenceCaseZero(key);
            }
        } catch (RuntimeException e) {
            log.error("ModelRules.taskPrecedencesMachine 构建优先级约束失败: 异常: {}", e.getMessage(), e);
            throw e;
        }
    }

    private void addPrecedenceCaseZero(String key) {
        String[] pair = ModelUtils.varNameReformat(key);
        String task1 = pair[0],
            m1 = pair[1],
            task2 = pair[2],
            m2 = pair[3];
        String task1Assignment = ModelUtils.varNameFormat(Arrays.asList(task1, m1)),
            task2Assignment = ModelUtils.varNameFormat(Arrays.asList(task2, m2));
        if (m1.equals(m2)) {
            Step t1 = indexSet.tasks.get(task1),
                t2 = indexSet.tasks.get(task2);
            Literal p = vars.precedence.get(key),
                assign1 = vars.assignment.get(task1Assignment),
                assign2 = vars.assignment.get(task2Assignment);
            int recipeChange = ModelUtils.timeUnitAmplifying(objectLoader.recipeChangeTime, true);
            if (!t1.getFlowRecipe().equals(t2.getLeftFlowRecipe())) model
                .addLessOrEqual(
                    LinearExpr.affine(vars.end.get(task1), 1, recipeChange),
                    vars.start.get(task2)
                )
                .onlyEnforceIf(new Literal[] { p, assign1, assign2 });
            if (!t1.getLeftFlowRecipe().equals(t2.getFlowRecipe())) model
                .addLessOrEqual(
                    LinearExpr.affine(vars.end.get(task2), 1, recipeChange),
                    vars.start.get(task1)
                )
                .onlyEnforceIf(new Literal[] { p.not(), assign1, assign2 });
        }
    }

    public void lotFlowSequence() {
        for (Lot lot : objectLoader.lots.values()) {
            if (!indexSet.lotList.contains(lot.getLotId()) || lot.getLotFlow() == null) continue;
            List<Step> flow = new ArrayList<>(lot.getLotFlow().values());
            for (int i = 0; i < flow.size() - 1; i++) {
                String taskI = ModelUtils.taskNameFormat(lot.getLotId(), flow.get(i).getStepAbsSeq()),
                    taskJ = ModelUtils.taskNameFormat(lot.getLotId(), flow.get(i + 1).getStepAbsSeq());
                if (!indexSet.taskIdx.contains(taskI) || !indexSet.taskIdx.contains(taskJ)) continue;
                addFlowSequenceConstraint(taskI, taskJ);
            }
        }
    }

    private void addFlowSequenceConstraint(String taskI, String taskJ) {
        for (String machine : indexSet.tasks.get(taskI).getEqpList().keySet())
            for (String machine2 : indexSet.tasks.get(taskJ).getEqpList().keySet()) {
                int[] t1 = objectLoader.machines
                    .get(machine)
                    .getProcessTime(indexSet.tasks.get(taskI), false);
                int pitch = ModelUtils.timeUnitAmplifying(t1[2], true);
                int[] t2 = objectLoader.machines
                    .get(machine2)
                    .getProcessTime(indexSet.tasks.get(taskJ), false);
                int pre = ModelUtils.timeUnitAmplifying(t2[1], true),
                    lotTrans = ModelUtils.timeUnitAmplifying(objectLoader.lotTransTime, true);
                Literal[] enforcement = {
                    vars.assignment.get(ModelUtils.varNameFormat(Arrays.asList(taskI, machine))),
                    vars.assignment.get(ModelUtils.varNameFormat(Arrays.asList(taskJ, machine2))),
                };
                model
                    .addLessOrEqual(
                        LinearExpr.affine(vars.end.get(taskI), 1, pitch + lotTrans),
                        LinearExpr.affine(vars.start.get(taskJ), 1, -pre)
                    )
                    .onlyEnforceIf(enforcement);
            }
    }

    public void machineNonOverlap() {
        for (List<IntervalVar> intervals : vars.intervalsPerResources.values())
            if (intervals.size() > 1) model.addNoOverlap(intervals);
    }

    public void reticleNonOverlap() {
        for (List<IntervalVar> intervals : vars.intervalsPerReticles.values())
            if (intervals.size() > 1) model.addNoOverlap(intervals);
    }

    public void markLotRule() {
        try {
            for (String i : indexSet.taskIdx) {
                Step t = indexSet.tasks.get(i);
                if (
                    t.getAssignMachine() != null || t.getEqpList() == null || t.getEqpList().isEmpty()
                ) continue;
                for (var e : t.getEqpList().entrySet()) {
                    String k = e.getKey();
                    int v = Math.max(objectLoader.machines.get(k).getReserveLotCompleteTime(), e.getValue());
                    if (!indexSet.lotList.contains(t.getLotId())) continue;
                    int[] tt = objectLoader.machines.get(k).getProcessTime(t, false);
                    int pre = ModelUtils.timeUnitAmplifying(tt[1], true);
                    model
                        .addGreaterOrEqual(
                            LinearExpr.affine(vars.start.get(i), 1, -pre),
                            ModelUtils.timeUnitAmplifying(v, true)
                        )
                        .onlyEnforceIf(vars.assignment.get(ModelUtils.varNameFormat(Arrays.asList(i, k))));
                }
            }
        } catch (RuntimeException e) {
            log.error("ModelRules.markLotRule 构建 mark lot 约束失败: 异常: {}", e.getMessage(), e);
            throw e;
        }
    }

    public void fixReticleSeq() {
        Map<String, List<Object[]>> eqpFixLots = new LinkedHashMap<>();
        for (String i : indexSet.taskIdx) {
            Step task = indexSet.tasks.get(i);
            if (
                task.getAssignMachine() != null || task.getEqpList() == null || task.getEqpList().isEmpty()
            ) continue;
            if (task.getLastSkdSeq() == null || task.getLastSkdSeq().trim().isEmpty()) continue;
            Reticle ret = task.getReticleId() == null ? null : objectLoader.reticles.get(task.getReticleId());
            if (
                ret != null &&
                ret.getEarliestAvailableLocation() != null &&
                ret.getEarliestAvailableLocation().equals(task.getEqpList().keySet().iterator().next())
            ) continue;
            for (String eqp : task.getEqpList().keySet()) {
                eqpFixLots
                    .computeIfAbsent(eqp, x -> new ArrayList<>())
                    .add(new Object[] { i, task.getLastProcessStart() });
                break;
            }
        }
        for (List<Object[]> tasks : eqpFixLots.values()) {
            if (tasks.size() < 2) continue;
            tasks.sort((a, b) -> Integer.compare((Integer) a[1], (Integer) b[1]));
            for (int j = 0; j < tasks.size() - 1; j++) model.addGreaterOrEqual(
                vars.start.get((String) tasks.get(j + 1)[0]),
                vars.end.get((String) tasks.get(j)[0])
            );
        }
    }

    public void reticleBufferTime() {
        try {
            for (List<String> reqTasks : indexSet.reticleRequirements.values()) {
                for (int i = 0; i < reqTasks.size(); i++) for (int j = i + 1; j < reqTasks.size(); j++) {
                    String task1 = reqTasks.get(i),
                        task2 = reqTasks.get(j);
                    String machine1 = indexSet.tasks.get(task1).getEqpList().keySet().iterator().next();
                    int[] g1 = objectLoader.machines
                        .get(machine1)
                        .getProcessTime(indexSet.tasks.get(task1), false);
                    int pre1 = ModelUtils.timeUnitAmplifying(g1[1], true),
                        pitch1 = ModelUtils.timeUnitAmplifying(g1[2], true);
                    String machine2 = indexSet.tasks.get(task2).getEqpList().keySet().iterator().next();
                    int[] g2 = objectLoader.machines
                        .get(machine2)
                        .getProcessTime(indexSet.tasks.get(task2), false);
                    int pre2 = ModelUtils.timeUnitAmplifying(g2[1], true),
                        pitch2 = ModelUtils.timeUnitAmplifying(g2[2], true);
                    if (
                        indexSet.preTasks.containsKey(task1) && indexSet.preTasks.containsKey(task2)
                    ) continue;

                    if (indexSet.preTasks.containsKey(task1)) {
                        if (indexSet.tasks.get(task2).getEqpList().size() != 1) {
                            log.error("RETICLE BUFFER ADD FAIL " + task1 + " and " + task2);
                            continue;
                        }
                        if (!machine1.equals(machine2)) {
                            int buffer = getBufferTime(machine1, machine2);
                            BoolVar temp1 = model.newBoolVar("temp1-" + task1 + "-" + task2),
                                temp2 = model.newBoolVar("temp2-" + task1 + "-" + task2);
                            model
                                .addGreaterOrEqual(
                                    LinearExpr.affine(vars.end.get(task2), 1, pitch2),
                                    indexSet.preTasks.get(task1).getStartTime() - pre1 - buffer
                                )
                                .onlyEnforceIf(temp1);
                            model
                                .addGreaterOrEqual(
                                    LinearExpr.affine(vars.start.get(task2), 1, buffer + pre2 + pitch1),
                                    indexSet.preTasks.get(task1).getEndTime()
                                )
                                .onlyEnforceIf(temp2);
                            model.addBoolOr(new Literal[] { temp1, temp2 });
                        }
                        continue;
                    } // PDF pages 50–51 skip lines 344–389. Reconstructed by symmetry from the first case.

                    if (indexSet.preTasks.containsKey(task2)) {
                        if (indexSet.tasks.get(task1).getEqpList().size() != 1) {
                            log.error("RETICLE BUFFER ADD FAIL " + task1 + " and " + task2);
                            continue;
                        }
                        if (!machine1.equals(machine2)) {
                            int buffer = getBufferTime(machine1, machine2);
                            BoolVar temp1 = model.newBoolVar("temp1-" + task1 + "-" + task2),
                                temp2 = model.newBoolVar("temp2-" + task1 + "-" + task2);
                            model
                                .addGreaterOrEqual(
                                    LinearExpr.affine(vars.end.get(task1), 1, pitch1),
                                    indexSet.preTasks.get(task2).getStartTime() - pre2 - buffer
                                )
                                .onlyEnforceIf(temp1);
                            model
                                .addGreaterOrEqual(
                                    LinearExpr.affine(vars.start.get(task1), 1, buffer + pre1 + pitch2),
                                    indexSet.preTasks.get(task2).getEndTime()
                                )
                                .onlyEnforceIf(temp2);
                            model.addBoolOr(new Literal[] { temp1, temp2 });
                        }
                        continue;
                    }
                    // Inferred ordering for two unscheduled tasks on different machines.
                    if (!machine1.equals(machine2)) {
                        int buffer = getBufferTime(machine1, machine2);
                        Literal order = vars.precedence.get(
                            ModelUtils.varNameFormat(Arrays.asList(task1, machine1, task2, machine2))
                        );
                        Literal a = vars.assignment.get(ModelUtils.varNameFormat(List.of(task1, machine1)));
                        Literal b = vars.assignment.get(ModelUtils.varNameFormat(List.of(task2, machine2)));
                        model
                            .addGreaterOrEqual(
                                vars.start.get(task2),
                                LinearExpr.affine(vars.end.get(task1), 1, pitch1 + pre2 + buffer)
                            )
                            .onlyEnforceIf(new Literal[] { order, a, b });
                        model
                            .addGreaterOrEqual(
                                vars.start.get(task1),
                                LinearExpr.affine(vars.end.get(task2), 1, pitch2 + pre1 + buffer)
                            )
                            .onlyEnforceIf(new Literal[] { order.not(), a, b });
                    }
                }
            }
        } catch (RuntimeException e) {
            log.error(
                "ModelRules.reticleBufferTime 构建 reticle buffer 约束失败: 异常: {}",
                e.getMessage(),
                e
            );
            throw e;
        }
    }

    private int getBufferTime(String machine1, String machine2) {
        boolean a1 = objectLoader.machines.get(machine1).isRtlLoadportAuto(),
            a2 = objectLoader.machines.get(machine2).isRtlLoadportAuto();
        if (a1 && a2) return ModelUtils.timeUnitAmplifying(
            2 * objectLoader.reticleAutoTransTime + objectLoader.reticleIrisTime,
            true
        );
        if (!a1 && !a2) return ModelUtils.timeUnitAmplifying(
            2 * objectLoader.reticleManualTransTime + objectLoader.reticleIrisTime,
            true
        );
        return ModelUtils.timeUnitAmplifying(
            objectLoader.reticleManualTransTime +
                objectLoader.reticleAutoTransTime +
                objectLoader.reticleIrisTime,
            true
        );
    }

    public void qtRule(boolean hardConstraint) {
        int horizon = ModelUtils.timeUnitAmplifying(ModelConfig.MAXIMUM_MAKE_SPAN, true);
        vars.qtViolations = new LinkedHashMap<>();
        vars.qtViolationsBuffer = new LinkedHashMap<>();
        for (Lot lot : objectLoader.lots.values()) {
            if (
                lot.getLotId() == null ||
                !indexSet.lotList.contains(lot.getLotId()) ||
                lot.getLotQtimeTable() == null
            ) continue;
            for (QueueTime qt : lot.getLotQtimeTable().values()) {
                if (qt.getEndStepAbsSeq() < qt.getStartStepAbsSeq()) continue;
                String varName = ModelUtils.varNameFormat(Arrays.asList(lot.getLotId(), qt.getQtId()));
                (qt.getQtimeBuffer() == 0 ? vars.qtViolations : vars.qtViolationsBuffer).computeIfAbsent(
                    varName,
                    k -> model.newIntVar(0, horizon, lot.getLotId() + "&qt_vio&" + qt.getQtId())
                );
                String taskI = ModelUtils.taskNameFormat(
                    lot.getLotId(),
                    String.valueOf(qt.getStartStepAbsSeq())
                );
                String taskJ = ModelUtils.taskNameFormat(
                    lot.getLotId(),
                    String.valueOf(qt.getEndStepAbsSeq())
                );
                if (qt.getRemainingQt() != null) {
                    qtRemainingIn(varName, qt, taskJ, hardConstraint);
                    qtRemainingOut(varName, qt, taskJ, hardConstraint);
                } else {
                    if (!vars.start.containsKey(taskI) || !vars.start.containsKey(taskJ)) {
                        log.info(qt.getQtId() + " error qt data or stoprun qt");
                        continue;
                    }
                    qtViolationInIn(varName, qt, taskI, taskJ, hardConstraint);
                    qtViolationInOut(varName, qt, taskI, taskJ, hardConstraint);
                    qtViolationOutIn(varName, qt, taskI, taskJ, hardConstraint);
                    qtViolationOutOut(varName, qt, taskI, taskJ, hardConstraint);
                }
            }
        }
    }

    private void qtRemainingIn(String varName, QueueTime qt, String taskJ, boolean hardConstraint) {
        int remainingQt = ModelUtils.timeUnitAmplifying(qt.getRemainingQt(), true),
            qtimeBuffer = ModelUtils.timeUnitAmplifying(qt.getQtimeBuffer(), true);
        if (!QtTypeEnum.isJobIn(qt.getEndStepQtType())) return;
        for (String machine : indexSet.tasks.get(taskJ).getEqpList().keySet()) {
            Literal assignmentVar = vars.assignment.get(
                ModelUtils.varNameFormat(Arrays.asList(taskJ, machine))
            );
            int[] pt = objectLoader.machines.get(machine).getProcessTime(indexSet.tasks.get(taskJ), false);
            int offset = -ModelUtils.timeUnitAmplifying(pt[1], true);
            IntVar time = vars.start.get(taskJ);
            LinearArgument adjusted = LinearExpr.affine(time, 1, offset);
            if (qt.getMinQtLimit() != null) model
                .addGreaterOrEqual(adjusted, remainingQt)
                .onlyEnforceIf(assignmentVar);
            if (qt.getMaxQtLimit() != null) {
                if (hardConstraint) model
                    .addLessOrEqual(adjusted, remainingQt + qtimeBuffer)
                    .onlyEnforceIf(assignmentVar);
                else model
                    .addGreaterOrEqual(
                        (qtimeBuffer == 0 ? vars.qtViolations : vars.qtViolationsBuffer).get(varName),
                        LinearExpr.affine(time, 1, offset - remainingQt - qtimeBuffer)
                    )
                    .onlyEnforceIf(assignmentVar);
            }
        }
    }

    private void qtRemainingOut(String varName, QueueTime qt, String taskJ, boolean hardConstraint) {
        int remainingQt = ModelUtils.timeUnitAmplifying(qt.getRemainingQt(), true),
            qtimeBuffer = ModelUtils.timeUnitAmplifying(qt.getQtimeBuffer(), true);
        if (!QtTypeEnum.isJobOut(qt.getEndStepQtType())) return;
        for (String machine : indexSet.tasks.get(taskJ).getEqpList().keySet()) {
            Literal assignmentVar = vars.assignment.get(
                ModelUtils.varNameFormat(Arrays.asList(taskJ, machine))
            );
            int[] pt = objectLoader.machines.get(machine).getProcessTime(indexSet.tasks.get(taskJ), false);
            int offset = getEndVarOffset(taskJ, ModelUtils.timeUnitAmplifying(pt[2], true));
            IntVar time = vars.end.get(taskJ);
            LinearArgument adjusted = LinearExpr.affine(time, 1, offset);
            if (qt.getMinQtLimit() != null) model
                .addGreaterOrEqual(adjusted, remainingQt)
                .onlyEnforceIf(assignmentVar);
            if (qt.getMaxQtLimit() != null) {
                if (hardConstraint) model
                    .addLessOrEqual(adjusted, remainingQt + qtimeBuffer)
                    .onlyEnforceIf(assignmentVar);
                else model
                    .addGreaterOrEqual(
                        (qtimeBuffer == 0 ? vars.qtViolations : vars.qtViolationsBuffer).get(varName),
                        LinearExpr.affine(time, 1, offset - remainingQt - qtimeBuffer)
                    )
                    .onlyEnforceIf(assignmentVar);
            }
        }
    }

    private void qtViolationInIn(
        String varName,
        QueueTime qt,
        String taskI,
        String taskJ,
        boolean hardConstraint
    ) {
        if (
            !QtTypeEnum.isJobIn(qt.getStartStepQtType()) || !QtTypeEnum.isJobIn(qt.getEndStepQtType())
        ) return;
        for (String machine : indexSet.tasks.get(taskJ).getEqpList().keySet())
            for (String machine2 : indexSet.tasks.get(taskI).getEqpList().keySet()) {
                String assignmentVar = ModelUtils.varNameFormat(Arrays.asList(taskJ, machine)),
                    assignmentVar2 = ModelUtils.varNameFormat(Arrays.asList(taskI, machine2));
                int[] ptJ = objectLoader.machines
                        .get(machine)
                        .getProcessTime(indexSet.tasks.get(taskJ), false),
                    ptI = objectLoader.machines
                        .get(machine2)
                        .getProcessTime(indexSet.tasks.get(taskI), false);
                int offsetJ = -ModelUtils.timeUnitAmplifying(ptJ[1], true);
                int offsetI = -ModelUtils.timeUnitAmplifying(ptI[1], true);
                LinearArgument stepsInterval = LinearExpr.sum(new LinearArgument[] {
                    vars.start.get(taskJ),
                    LinearExpr.affine(vars.start.get(taskI), -1, offsetJ - offsetI),
                });
                if (hardConstraint) addQtRuleConstraint(stepsInterval, qt, assignmentVar, assignmentVar2);
                else addQtViolationConstraint(varName, stepsInterval, qt, assignmentVar, assignmentVar2);
            }
    }

    private void qtViolationInOut(
        String varName,
        QueueTime qt,
        String taskI,
        String taskJ,
        boolean hardConstraint
    ) {
        if (
            !QtTypeEnum.isJobIn(qt.getStartStepQtType()) || !QtTypeEnum.isJobOut(qt.getEndStepQtType())
        ) return;
        for (String machine : indexSet.tasks.get(taskJ).getEqpList().keySet())
            for (String machine2 : indexSet.tasks.get(taskI).getEqpList().keySet()) {
                String assignmentVar = ModelUtils.varNameFormat(Arrays.asList(taskJ, machine)),
                    assignmentVar2 = ModelUtils.varNameFormat(Arrays.asList(taskI, machine2));
                int[] ptJ = objectLoader.machines
                        .get(machine)
                        .getProcessTime(indexSet.tasks.get(taskJ), false),
                    ptI = objectLoader.machines
                        .get(machine2)
                        .getProcessTime(indexSet.tasks.get(taskI), false);
                int offsetJ = getEndVarOffset(taskJ, ModelUtils.timeUnitAmplifying(ptJ[2], true));
                int offsetI = -ModelUtils.timeUnitAmplifying(ptI[1], true);
                LinearArgument stepsInterval = LinearExpr.sum(new LinearArgument[] {
                    vars.end.get(taskJ),
                    LinearExpr.affine(vars.start.get(taskI), -1, offsetJ - offsetI),
                });
                if (hardConstraint) addQtRuleConstraint(stepsInterval, qt, assignmentVar, assignmentVar2);
                else addQtViolationConstraint(varName, stepsInterval, qt, assignmentVar, assignmentVar2);
            }
    }

    private void qtViolationOutIn(
        String varName,
        QueueTime qt,
        String taskI,
        String taskJ,
        boolean hardConstraint
    ) {
        if (
            !QtTypeEnum.isJobOut(qt.getStartStepQtType()) || !QtTypeEnum.isJobIn(qt.getEndStepQtType())
        ) return;
        for (String machine : indexSet.tasks.get(taskJ).getEqpList().keySet())
            for (String machine2 : indexSet.tasks.get(taskI).getEqpList().keySet()) {
                String assignmentVar = ModelUtils.varNameFormat(Arrays.asList(taskJ, machine)),
                    assignmentVar2 = ModelUtils.varNameFormat(Arrays.asList(taskI, machine2));
                int[] ptJ = objectLoader.machines
                        .get(machine)
                        .getProcessTime(indexSet.tasks.get(taskJ), false),
                    ptI = objectLoader.machines
                        .get(machine2)
                        .getProcessTime(indexSet.tasks.get(taskI), false);
                int offsetJ = -ModelUtils.timeUnitAmplifying(ptJ[1], true);
                int offsetI = getEndVarOffset(taskI, ModelUtils.timeUnitAmplifying(ptI[2], true));
                LinearArgument stepsInterval = LinearExpr.sum(new LinearArgument[] {
                    vars.start.get(taskJ),
                    LinearExpr.affine(vars.end.get(taskI), -1, offsetJ - offsetI),
                });
                if (hardConstraint) addQtRuleConstraint(stepsInterval, qt, assignmentVar, assignmentVar2);
                else addQtViolationConstraint(varName, stepsInterval, qt, assignmentVar, assignmentVar2);
            }
    }

    private void qtViolationOutOut(
        String varName,
        QueueTime qt,
        String taskI,
        String taskJ,
        boolean hardConstraint
    ) {
        if (
            !QtTypeEnum.isJobOut(qt.getStartStepQtType()) || !QtTypeEnum.isJobOut(qt.getEndStepQtType())
        ) return;
        for (String machine : indexSet.tasks.get(taskJ).getEqpList().keySet())
            for (String machine2 : indexSet.tasks.get(taskI).getEqpList().keySet()) {
                String assignmentVar = ModelUtils.varNameFormat(Arrays.asList(taskJ, machine)),
                    assignmentVar2 = ModelUtils.varNameFormat(Arrays.asList(taskI, machine2));
                int[] ptJ = objectLoader.machines
                        .get(machine)
                        .getProcessTime(indexSet.tasks.get(taskJ), false),
                    ptI = objectLoader.machines
                        .get(machine2)
                        .getProcessTime(indexSet.tasks.get(taskI), false);
                int offsetJ = getEndVarOffset(taskJ, ModelUtils.timeUnitAmplifying(ptJ[2], true));
                int offsetI = getEndVarOffset(taskI, ModelUtils.timeUnitAmplifying(ptI[2], true));
                LinearArgument stepsInterval = LinearExpr.sum(new LinearArgument[] {
                    vars.end.get(taskJ),
                    LinearExpr.affine(vars.end.get(taskI), -1, offsetJ - offsetI),
                });
                if (hardConstraint) addQtRuleConstraint(stepsInterval, qt, assignmentVar, assignmentVar2);
                else addQtViolationConstraint(varName, stepsInterval, qt, assignmentVar, assignmentVar2);
            }
    }

    private int getEndVarOffset(String taskIdx, int pitchTime) {
        return pitchTime;
    }

    private void addQtViolationConstraint(
        String varName,
        LinearArgument stepsInterval,
        QueueTime qt,
        String assignmentVar1,
        String assignmentVar2
    ) {
        Literal[] enforcement = { vars.assignment.get(assignmentVar1), vars.assignment.get(assignmentVar2) };
        if (qt.getMaxQtLimit() != null) {
            int maxQtLimit = ModelUtils.timeUnitAmplifying(qt.getMaxQtLimit(), true),
                qtimeBuffer = ModelUtils.timeUnitAmplifying(qt.getQtimeBuffer(), true);
            LinearArgument excess = LinearExpr.sum(new LinearArgument[] {
                stepsInterval,
                model.newConstant(-qtimeBuffer - maxQtLimit),
            });
            model
                .addGreaterOrEqual(
                    (qtimeBuffer == 0 ? vars.qtViolations : vars.qtViolationsBuffer).get(varName),
                    excess
                )
                .onlyEnforceIf(enforcement);
        }
        if (qt.getMinQtLimit() != null) {
            int minQtLimit = ModelUtils.timeUnitAmplifying(qt.getMinQtLimit(), true);
            model.addGreaterOrEqual(stepsInterval, minQtLimit).onlyEnforceIf(enforcement);
        }
    }

    private void addQtRuleConstraint(
        LinearArgument stepsInterval,
        QueueTime qt,
        String assignmentVar1,
        String assignmentVar2
    ) {
        Literal[] enforcement = { vars.assignment.get(assignmentVar1), vars.assignment.get(assignmentVar2) };
        if (qt.getMaxQtLimit() != null) {
            int maxQtLimit = ModelUtils.timeUnitAmplifying(qt.getMaxQtLimit(), true),
                qtimeBuffer = ModelUtils.timeUnitAmplifying(qt.getQtimeBuffer(), true);
            LinearArgument excess = LinearExpr.sum(new LinearArgument[] {
                stepsInterval,
                model.newConstant(-qtimeBuffer - maxQtLimit),
            });
            model.addLessOrEqual(excess, 0).onlyEnforceIf(enforcement);
        }
        if (qt.getMinQtLimit() != null) {
            int minQtLimit = ModelUtils.timeUnitAmplifying(qt.getMinQtLimit(), true);
            model.addGreaterOrEqual(stepsInterval, minQtLimit).onlyEnforceIf(enforcement);
        }
    }
}
