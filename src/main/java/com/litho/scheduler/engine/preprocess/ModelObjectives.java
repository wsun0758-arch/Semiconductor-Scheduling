package com.litho.scheduler.engine.preprocess;

import com.google.ortools.linearsolver.*;
import com.litho.scheduler.port.ObjectLoader;
import java.util.*;

public class ModelObjectives {

    private final ModelIndex indexSet;
    private final ModelVariables vars;
    private final MPSolver model;
    private final ObjectLoader objectLoader;

    public ModelObjectives(
        ModelIndex indexSet,
        ModelVariables vars,
        MPSolver model,
        ObjectLoader objectLoader
    ) {
        this.indexSet = indexSet;
        this.vars = vars;
        this.model = model;
        this.objectLoader = objectLoader;
    }

    public static final double RETICLE_TRAIN_LOAD_BALANCE_WEIGHT = 0.01;

    public void setObjectives() {
        MPObjective obj = model.objective();
        for (MPVariable v : vars.reticleAssignments.values()) obj.setCoefficient(v, 1.0);
        if (vars.recipeAssignments != null) for (MPVariable v : vars.recipeAssignments.values())
            obj.setCoefficient(v, 1.0);
        obj.setCoefficient(vars.eqpMaxLoad, RETICLE_TRAIN_LOAD_BALANCE_WEIGHT);
        obj.setCoefficient(vars.eqpMinLoad, -RETICLE_TRAIN_LOAD_BALANCE_WEIGHT);
        obj.setMinimization();
    }
}
