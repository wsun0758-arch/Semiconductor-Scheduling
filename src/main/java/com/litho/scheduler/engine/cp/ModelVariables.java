package com.litho.scheduler.engine.cp;

import com.google.ortools.sat.*;
import com.litho.scheduler.domain.*;
import com.litho.scheduler.port.ObjectLoader;
import com.litho.scheduler.util.*;
import java.util.*;

public class ModelVariables {

    public final ModelIndex indexSet;
    public final ObjectLoader objectLoader;
    public final CpModel model;
    public Map<String, BoolVar> assignment, precedence;
    public Map<String, IntVar> start, end, duration, qtViolations, qtViolationsBuffer;
    public Map<String, LinearArgument> waferEnd;
    public IntVar makeSpan, makeSpanMin;
    public Map<String, List<IntervalVar>> intervalsPerResources = new LinkedHashMap<>();
    public Map<String, List<IntervalVar>> intervalsPerReticles = new LinkedHashMap<>();
    public Map<String, IntVar> makeSpanEqpGroupMax = new LinkedHashMap<>();
    public Map<String, IntVar> makeSpanEqpGroupMin = new LinkedHashMap<>();
    public Map<String, IntVar> makeSpanMachine = new LinkedHashMap<>();
    public Map<String, List<int[]>> fixMachineInterval = new LinkedHashMap<>();
    public Map<String, List<int[]>> fixReticleInterval = new LinkedHashMap<>();

    public ModelVariables(ModelIndex indexSet, ObjectLoader objectLoader, CpModel model) {
        this.indexSet = indexSet;
        this.objectLoader = objectLoader;
        this.model = model;
    }

    public void buildVariables(int buffer) {
        assignment = new LinkedHashMap<>();
        start = new LinkedHashMap<>();
        end = new LinkedHashMap<>();
        waferEnd = new LinkedHashMap<>();
        duration = new LinkedHashMap<>();
        List<String> downFilledMachines = new ArrayList<>(),
            reticleAdded = new ArrayList<>();
        for (String task : indexSet.taskIdx) {
            Step t = indexSet.tasks.get(task);
            if (t == null || t.getEqpList() == null || t.getEqpList().isEmpty()) continue;
            if (t.getAssignMachine() == null) buildStartEnd(task, buffer);
            if (t.getReticleId() != null) buildIntervalsPerReticles(task, reticleAdded);
            for (String machine : t.getEqpList().keySet()) {
                if (t.getAssignMachine() == null) buildAssignment(task, machine);
                buildIntervalsPerResource(task, machine, downFilledMachines);
            }
        }
        buildPrecedenceMachine();
        addFixInterval();
    }

    private void buildAssignment(String task, String machine) {
        String varName = ModelUtils.varNameFormat(List.of(task, machine));
        BoolVar v = model.newBoolVar("X-" + varName);
        if (indexSet.tasks.get(task).getEqpList().size() == 1) model.addEquality(v, 1);
        assignment.put(varName, v);
        int release = indexSet.tasks.get(task).getEqpList().get(machine);
        model.addGreaterOrEqual(start.get(task), release);
    }

    private void buildPrecedenceMachine() {
        precedence = new LinkedHashMap<>();
        for (int i = 0; i < indexSet.taskIdx.size() - 1; i++) {
            Step taskI = indexSet.tasks.get(indexSet.taskIdx.get(i));
            if (taskI == null || taskI.getEqpList() == null) continue;
            for (int j = i + 1; j < indexSet.taskIdx.size(); j++) {
                Step taskJ = indexSet.tasks.get(indexSet.taskIdx.get(j));
                if (taskJ == null || taskJ.getEqpList() == null) continue;
                for (String mi : taskI.getEqpList().keySet())
                    for (String mj : taskJ.getEqpList().keySet()) {
                        if (precedenceVarSkipCondition(i, j, mi, mj)) continue;
                        String varName = ModelUtils.varNameFormat(
                            Arrays.asList(indexSet.taskIdx.get(i), mi, indexSet.taskIdx.get(j), mj)
                        );
                        precedence.put(varName, model.newBoolVar("precede-" + varName));
                    }
            }
        }
    }

    private boolean precedenceVarSkipCondition(int i, int j, String mi, String mj) {
        Step taskI = indexSet.tasks.get(indexSet.taskIdx.get(i)),
            taskJ = indexSet.tasks.get(indexSet.taskIdx.get(j));
        if (taskI.getAssignMachine() != null && taskJ.getAssignMachine() != null) return true;
        if (mi.equals(mj)) return false;
        if (
            taskI.getReticleId() != null &&
            taskI.getReticleId().equals(taskJ.getReticleId()) &&
            !ComUtils.isNullNaN(taskI.getReticleId())
        ) return false;
        return true;
    }

    private void buildStartEnd(String i, int buffer) {
        int releaseTime = ModelUtils.timeUnitAmplifying(
            Math.max(indexSet.tasks.get(i).getReleaseTime(), 0),
            true
        );
        int horizon = ModelUtils.timeUnitAmplifying(ModelConfig.MAXIMUM_MAKE_SPAN, true);
        start.put(i, model.newIntVar(releaseTime + buffer, horizon, "start-" + i));
        end.put(i, model.newIntVar(releaseTime + buffer, horizon, "end-" + i));
        waferEnd.put(i, LinearExpr.term(start.get(i), indexSet.tasks.get(i).getWaferCount()));
        duration.put(i, model.newIntVar(0, horizon, "duration-" + i));
        model.addEquality(LinearExpr.sum(new LinearArgument[] { start.get(i), duration.get(i) }), end.get(i));
    }

    private void buildIntervalsPerResource(String i, String machine, List<String> downFilledMachines) {
        Step task = indexSet.tasks.get(i);
        String assignmentVarName = ModelUtils.varNameFormat(List.of(i, machine));
        Equipment eqp = objectLoader.machines.get(machine);
        int[] pt = eqp.getProcessTime(task, false);
        int indexTime = ModelUtils.timeUnitAmplifying(pt[0], true);
        int pitchTime = ModelUtils.timeUnitAmplifying(pt[2], true);
        if (!makeSpanMachine.containsKey(machine)) makeSpanMachine.put(
            machine,
            model.newIntVar(
                0,
                ModelUtils.timeUnitAmplifying(ModelConfig.MAXIMUM_MAKE_SPAN, true),
                "make_span_machine_" + machine
            )
        );
        if (task.getAssignMachine() != null) {
            fixMachineInterval
                .computeIfAbsent(machine, k -> new ArrayList<>())
                .add(new int[] { task.getStartTime(), task.getEndTime() });
        } else {
            BoolVar aVar = assignment.get(assignmentVarName);
            model.addEquality(duration.get(i), indexTime).onlyEnforceIf(aVar);
            IntervalVar iv = model.newOptionalIntervalVar(
                start.get(i),
                duration.get(i),
                end.get(i),
                aVar,
                "interval-" + i + "-" + machine
            );
            intervalsPerResources.computeIfAbsent(machine, k -> new ArrayList<>()).add(iv);
            if (!ModelConfig.IS_LOAD_BALANCE || (task.getStartTime() == -1 && task.getEndTime() == -1)) model
                .addGreaterOrEqual(makeSpanMachine.get(machine), end.get(i))
                .onlyEnforceIf(aVar);
        }
        if (downFilledMachines.contains(machine)) return;
        downFilledMachines.add(machine);
        addDownIntervals(machine, eqp, "machine");
        addReservationIntervals(machine, eqp, "machine");
    }

    private void addDownIntervals(String resourceName, Object resource, String resourceType) {
        List<int[]> scheduledDown = new ArrayList<>();
        if (resourceType.equals("machine")) {
            Equipment m = (Equipment) resource;
            if (m.getScheduledDown() != null) for (var tp : m.getScheduledDown())
                scheduledDown.add(new int[] { tp.getStartTime(), tp.getEndTime() });
        } else {
            Reticle r = (Reticle) resource;
            if (r.getScheduledDown() != null) for (var tp : r.getScheduledDown())
                scheduledDown.add(new int[] { tp.getStartTime(), tp.getEndTime() });
        }
        for (IntervalUtils.Interval downTime : IntervalUtils.unionHole(scheduledDown)) {
            int downStart = ModelUtils.timeUnitAmplifying(downTime.leftValue(), true),
                downEnd = ModelUtils.timeUnitAmplifying(downTime.rightValue(), true);
            IntervalVar iv = model.newFixedSizeIntervalVar(
                model.newConstant(downStart),
                downEnd - downStart,
                "interval-" + downStart + "-" + downEnd + "-" + resourceName
            );
            (resourceType.equals("machine") ? intervalsPerResources : intervalsPerReticles)
                .computeIfAbsent(resourceName, k -> new ArrayList<>())
                .add(iv);
        }
    }

    private void addReservationIntervals(String resourceName, Object resource, String resourceType) {
        if (resourceType.equals("machine")) {
            Equipment m = (Equipment) resource;
            if (m.getReserveLotCompleteTime() > 0) {
                int rsv = ModelUtils.timeUnitAmplifying(m.getReserveLotCompleteTime(), true);
                IntervalVar iv = model.newIntervalVar(
                    model.newConstant(0),
                    model.newConstant(rsv),
                    model.newConstant(rsv),
                    "interval-reserve-" + resourceName
                );
                intervalsPerResources.computeIfAbsent(resourceName, k -> new ArrayList<>()).add(iv);
            }
        } else {
            Reticle r = (Reticle) resource;
            if (r.getEarliestAvailableTime() != null && r.getEarliestAvailableTime() > 0) {
                int earliest = ModelUtils.timeUnitAmplifying(r.getEarliestAvailableTime(), true);
                IntervalVar iv = model.newIntervalVar(
                    model.newConstant(0),
                    model.newConstant(earliest),
                    model.newConstant(earliest),
                    "interval-reserve-" + resourceName
                );
                intervalsPerReticles.computeIfAbsent(resourceName, k -> new ArrayList<>()).add(iv);
            }
        }
    }

    private void buildIntervalsPerReticles(String i, List<String> reticleAdded) {
        Step task = indexSet.tasks.get(i);
        String reticleId = task.getReticleId();
        if (task.getAssignMachine() != null) fixReticleInterval
            .computeIfAbsent(reticleId, k -> new ArrayList<>())
            .add(new int[] { task.getStartTime(), task.getEndTime() });
        else {
            IntervalVar iv = model.newIntervalVar(
                start.get(i),
                duration.get(i),
                end.get(i),
                "reticle-interval-" + i + "-" + reticleId
            );
            intervalsPerReticles.computeIfAbsent(reticleId, k -> new ArrayList<>()).add(iv);
        }
        Reticle reticle = objectLoader.reticles.get(reticleId);
        if (reticle != null && !reticleAdded.contains(reticleId)) {
            addDownIntervals(reticleId, reticle, "reticle");
            addReservationIntervals(reticleId, reticle, "reticle");
            reticleAdded.add(reticleId);
        }
    }

    private void addFixInterval() {
        for (var e : fixMachineInterval.entrySet())
            for (IntervalUtils.Interval interval : IntervalUtils.unionHole(e.getValue())) {
                int startV = interval.leftValue(),
                    endV = interval.rightValue();
                String name = "machine-interval-" + startV + "-" + endV + "-" + e.getKey();
                intervalsPerResources
                    .computeIfAbsent(e.getKey(), k -> new ArrayList<>())
                    .add(
                        model.newIntervalVar(
                            model.newConstant(startV),
                            model.newConstant(endV - startV),
                            model.newConstant(endV),
                            name
                        )
                    );
            }
        for (var e : fixReticleInterval.entrySet())
            for (IntervalUtils.Interval interval : IntervalUtils.unionHole(e.getValue())) {
                int startV = interval.leftValue(),
                    endV = interval.rightValue();
                String name = "reticle-interval-" + startV + "-" + endV + "-" + e.getKey();
                intervalsPerReticles
                    .computeIfAbsent(e.getKey(), k -> new ArrayList<>())
                    .add(
                        model.newIntervalVar(
                            model.newConstant(startV),
                            model.newConstant(endV - startV),
                            model.newConstant(endV),
                            name
                        )
                    );
            }
    }
}
