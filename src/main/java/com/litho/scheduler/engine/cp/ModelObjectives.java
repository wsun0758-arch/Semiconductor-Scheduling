package com.litho.scheduler.engine.cp;

import com.google.ortools.sat.*;
import com.litho.scheduler.common.SkdQtSceneEnum;
import com.litho.scheduler.port.ObjectLoader;
import com.litho.scheduler.util.*;
import java.util.*;

public class ModelObjectives {

    private final ModelIndex indexSet;
    private final ModelVariables vars;
    private final CpModel model;
    private final ObjectLoader objectLoader;

    public ModelObjectives(
        ModelIndex indexSet,
        ModelVariables vars,
        CpModel model,
        ObjectLoader objectLoader
    ) {
        this.indexSet = indexSet;
        this.vars = vars;
        this.model = model;
        this.objectLoader = objectLoader;
    }

    public void objMakeSpan() {
        vars.makeSpan = model.newIntVar(
            0,
            ModelUtils.timeUnitAmplifying(ModelConfig.MAXIMUM_MAKE_SPAN, true),
            "make_span"
        );
        model.addMaxEquality(vars.makeSpan, toLinearArgs(vars.end.values()));
        model.minimize(vars.makeSpan);
    }

    public void objQtViolation() {
        if (vars.qtViolationsBuffer != null) {
            LinearExpr obj = LinearExpr.newBuilder()
                .addTerm(
                    LinearExpr.sum(toLinearArgs(vars.qtViolations.values())),
                    ModelConfig.QT_VIOLATIONS_NO_BUFFER_PENALTY
                )
                .add(LinearExpr.sum(toLinearArgs(vars.qtViolationsBuffer.values())))
                .addTerm(superBulletVirtualSum(), ModelConfig.SUPER_BULLET_WAIT_PENALTY)
                .build();
            model.minimize(obj);
        } else model.minimize(LinearExpr.sum(toLinearArgs(vars.qtViolations.values())));
    }

    private LinearArgument superBulletVirtualSum() {
        List<LinearArgument> superBullet = new ArrayList<>();
        for (Map.Entry<String, IntVar> e : vars.qtViolations.entrySet())
            if (e.getKey().contains(SkdQtSceneEnum.SUPER_BULLET_VIRTUAL)) superBullet.add(e.getValue());
        return LinearExpr.sum(superBullet.toArray(new LinearArgument[0]));
    }

    public void objTotalMakeSpan() {
        int horizon = ModelUtils.timeUnitAmplifying(ModelConfig.MAXIMUM_MAKE_SPAN, true);
        vars.makeSpan = model.newIntVar(0, horizon, "make_span");
        model.addMaxEquality(vars.makeSpan, toLinearArgs(vars.makeSpanMachine.values()));
        vars.makeSpanMin = model.newIntVar(0, horizon, "make_span_min");
        model.addMinEquality(vars.makeSpanMin, toLinearArgs(vars.makeSpanMachine.values()));
        int numMachines = objectLoader.machines.size();
        if (!ModelConfig.IS_LOAD_BALANCE) model.minimize(
            objective(numMachines, vars.makeSpan, vars.makeSpanMachine.values())
        );
        else if (ModelConfig.IS_EQP_GROUP_LOAD_BALANCE) {
            loadBalanceEqpGroup();
            model.minimize(
                LinearExpr.newBuilder()
                    .addTerm(vars.makeSpan, numMachines)
                    .add(LinearExpr.sum(toLinearArgs(vars.makeSpanMachine.values())))
                    .add(eqpGroupBalanceExpr())
                    .build()
            );
        } else model.minimize(
            LinearExpr.newBuilder()
                .addTerm(vars.makeSpan, numMachines)
                .add(LinearExpr.sum(toLinearArgs(vars.makeSpanMachine.values())))
                .addTerm(vars.makeSpan, 1)
                .addTerm(vars.makeSpanMin, -1)
                .build()
        );
    }

    private LinearArgument objective(int numMachines, IntVar makeSpan, Iterable<IntVar> makeSpanMachines) {
        return LinearExpr.newBuilder()
            .addTerm(makeSpan, numMachines)
            .add(LinearExpr.sum(toLinearArgs(makeSpanMachines)))
            .build();
    }

    private LinearArgument eqpGroupBalanceExpr() {
        LinearExprBuilder builder = LinearExpr.newBuilder();
        for (String group : vars.makeSpanEqpGroupMax.keySet()) {
            builder.addTerm(vars.makeSpanEqpGroupMax.get(group), 1);
            builder.addTerm(vars.makeSpanEqpGroupMin.get(group), -1);
        }
        return builder.build();
    }

    public void objTotalEndTime() {
        model.minimize(LinearExpr.sum(toLinearArgsAny(vars.waferEnd.values())));
    }

    public void loadBalanceEqpGroup() {
        int horizon = ModelUtils.timeUnitAmplifying(ModelConfig.MAXIMUM_MAKE_SPAN, true);
        Map<String, List<IntVar>> eqpGroupMakeSpan = new LinkedHashMap<>();
        for (var e : objectLoader.machines.entrySet()) {
            if (!vars.makeSpanMachine.containsKey(e.getKey())) continue;
            for (String group : e.getValue().getEqpGroup())
                eqpGroupMakeSpan
                    .computeIfAbsent(group, k -> new ArrayList<>())
                    .add(vars.makeSpanMachine.get(e.getKey()));
        }
        for (var e : eqpGroupMakeSpan.entrySet()) {
            String group = e.getKey();
            vars.makeSpanEqpGroupMax.put(group, model.newIntVar(0, horizon, "make_span_max_" + group));
            model.addMaxEquality(vars.makeSpanEqpGroupMax.get(group), toLinearArgs(e.getValue()));
            vars.makeSpanEqpGroupMin.put(group, model.newIntVar(0, horizon, "make_span_min_" + group));
            model.addMinEquality(vars.makeSpanEqpGroupMin.get(group), toLinearArgs(e.getValue()));
        }
    }

    private static LinearArgument[] toLinearArgs(Iterable<IntVar> values) {
        List<LinearArgument> out = new ArrayList<>();
        for (IntVar v : values) out.add(v);
        return out.toArray(new LinearArgument[0]);
    }

    private static LinearArgument[] toLinearArgsAny(Iterable<LinearArgument> values) {
        List<LinearArgument> out = new ArrayList<>();
        for (LinearArgument v : values) out.add(v);
        return out.toArray(new LinearArgument[0]);
    }
}
