package com.litho.scheduler.engine.preprocess;

import com.litho.scheduler.domain.*;
import com.litho.scheduler.port.ObjectLoader;
import com.litho.scheduler.util.*;
import java.util.*;

public class ModelIndex {

    public final ObjectLoader objectLoader;
    public final Set<String> lotList;
    public Map<String, List<String>> recipeRequirements = new LinkedHashMap<>();
    public List<String> taskIdx = new ArrayList<>(),
        lots = new ArrayList<>();
    public Map<String, Step> tasks = new LinkedHashMap<>();
    public Map<String, List<String>> reticleRequirements = new LinkedHashMap<>();

    public ModelIndex(ObjectLoader objectLoader, Set<String> lotList) {
        this.objectLoader = objectLoader;
        this.lotList = lotList == null ? new LinkedHashSet<>() : lotList;
    }

    public void buildIndex() {
        taskIdx = new ArrayList<>();
        lots = new ArrayList<>();
        tasks = new LinkedHashMap<>();
        for (Lot lot : objectLoader.lots.values()) buildTaskIdx(lot);

        buildReticleRequirementsIdx();
        buildRecipeRequirementsIdx();
    }

    private void buildTaskIdx(Lot lot) {
        if (!lotList.isEmpty() && !lotList.contains(lot.getLotId())) return;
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

    private void buildRecipeRequirementsIdx() {
        for (String i : taskIdx) {
            Step task = tasks.get(i);
            if (task == null || ComUtils.isNullNaN(task.getFlowRecipe())) continue;
            recipeRequirements.computeIfAbsent(task.getFlowRecipe(), k -> new ArrayList<>()).add(i);
        }
    }
}
