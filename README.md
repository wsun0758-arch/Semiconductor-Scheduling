Litho Master Scheduling Algorithm — Workflow and Function Guide
> This document covers the reticle scheduling algorithm, lot-step machine assignment model, and fine-grained lot scheduling model.
> Following the actual invocation order across 10 Java files, it describes the inputs, outputs, called functions, and correspondence with the mathematical model for each stage. File paths are relative to `src/main/java/com/litho/scheduler/`.
Table of Contents
One-Line Summary
Overall Flowchart
Stage-by-Stage Details and Function Inventory
Mathematical Model and Code Mapping
Key Business Rules
Configuration Items
Integration with Litho Master Scheduling
Testing
---
One-Line Summary
Stratify pending lots by priority and current station, perform reticle pre-batching chunk by chunk, use OR-Tools CP-SAT to decide which machine and time window process each step, carry scheduled tasks into subsequent chunks, and finally write back machine event details and unscheduled reasons.
---
Overall Flowchart
```text
MainScheduler.mainScheduler(dataItf)
        │
        ▼
Stage 0  Input Loading
        ObjectLoader(productLineData, planAhead)
        │
        ▼
Stage 1  Stratification, Ordering, Chunking
        buildLotInternalLevel() → reorderingLotsInLevel()
        │
        ├── Iterate levels by objLoader.levelTable
        │   └── Loop getChunkLotList(); stop level if empty or total time limit exceeded
        │           │
        │           ▼
        │   Stage 2  Pre-Batching
        │           ModelPreprocess.run()
        │           │
        │           ▼
        │   Stage 3  Fine Lot Scheduling  LotSchedulerEngine.run()
        │           ① setIndexer() → setVariables()
        │           ② setRules() → setCustomRules()
        │           ③ setObjectives() → solve()
        │           ④ Feasible + post-optimise enabled → fix machines, cap makespan, re-solve
        │           │
        │           ▼
        │   Stage 4  Solution Interpretation & Cross-Chunk Handoff
        │           Feasible → ModelSolutions.interpretSolutions()
        │           Chunk succeeded → collect orgTasks, update preTasks
        │           Return to fetch next chunk
        ▼
Stage 5  Result Write-Back
        ResultsToDf.schedulerRecordDetail(false)
        ├── dataItf.setAlgResultDf(eqpEventDf)
        └── dataItf.setAlgUnschedulerReasonInfo(objLoader.unschedulerReason)
```
---
Stage-by-Stage Details and Function Inventory
Stage 0: Model Entry Point and Input Loading `application/MainScheduler.java`
Class.Method	Description
`MainScheduler.mainScheduler(DataInterfaceStruct dataItf)`	Static `void` entry point. Starts timing at entry and writes results back to the same `dataItf`.
`new ObjectLoader(dataItf.productLineData, dataItf.planAhead)`	Loads fab data and planning horizon. Subsequent stages access scheduling objects and level order via `lots`, `machines`, `reticles`, and `levelTable`.
`nullSignal()`	Passes `null` for `preTasks` on the first chunk; converted to an empty map when constructing the CP index.
Stage 1: Lot Stratification and Chunking `application/MainScheduler.java`
Method	Description
`buildLotInternalLevel()`	Creates 16 internal levels. Fixed lots go to level 0; others are routed by priority and station per the mapping table below.
`rearrangeLevelLots()`	Sorts by `getMaxRemainQt()` ascending, then calls `bundleLotsByReticle()`.
`bundleLotsByReticle()`	Groups lots sharing a reticle around that reticle's first occurrence. Lots without a specified reticle stay separate.
`reorderingLotsInLevel()`	For levels 1–5, counts consecutive small-wafer lots per candidate scanner on the first step; once the threshold is reached, scans forward for an insertable large lot.
`getChunkLotList()`	Drains level 0 at once; for levels 7–10, alternates attempts to pull lots for low-WIP machines; otherwise chunks by level.
`getChunkLotsByLevel()`	Takes the first $N$ lots in the level, appends same-FOUP lots from the remainder via `getLotSameFoup()`, and updates the level balance.

Raw Priority $p$	Scanner Ready-to-Prepare	BARC Current Station or Special Code Condition	Other Arrivals
Fixed lot or $p = 0$	0	0	0
$p = 1\text{–}5$	$p$	$p + 5$	$p + 10$
For example, three lots with priority 2 in the three states above enter levels 2, 7, and 12. Actual level consumption order is controlled by `levelTable`. BARC release-window calculation, batch release, and persistence in the design are outside these 10 files.
Stage 2: Reticle Pre-Batching `engine/preprocess/`
Class.Method	Description
`ModelPreprocess.run()`	Receives loader, per-round time limit, current chunk lot set, and historical tasks. The design expects pre-batching outputs to feed fine scheduling; verify concrete machine-fixing logic once this class is completed.
`ModelIndex.buildIndex()`	Iterates the chunk's lot flows and maps task IDs to steps via `buildTaskIdx()`.
`buildReticleRequirementsIdx()` / `buildRecipeRequirementsIdx()`	Aggregates tasks by reticle and flow recipe respectively, skipping records where the corresponding field is empty.
`ModelObjectives.setObjectives()`	Sets a minimization objective via `MPSolver.objective()`, combining reticle assignment, recipe assignment, and machine load spread.
Stage 3: Modeling and Solving `engine/lot/LotSchedulerEngine.java` + `engine/cp/`
`LotSchedulerEngine` extends `CpModelBase`. The base class builds the model and invokes the solver; the subclass adds hard Q-Time constraints and fine-scheduling objectives.
Class.Method	Description
`CpModelBase.setIndexer()` → `ModelIndex.buildIndex()`	Filters chunk tasks, merges historical `preTasks`, and builds the reticle requirement index.
`ModelIndex.preTerminateSteps()`	Filters candidate machines by current completion time, utilization, and Q-Time rules. If none are available, records `TIME_LIMIT_POSTPROCESS` and truncates the flow via `cleanUpFlow()`.
`CpModelBase.setVariables()` → `ModelVariables.buildVariables(0)`	Creates assignment, start, end, duration, precedence, and machine completion-time variables.
`buildIntervalsPerResource()` / `buildIntervalsPerReticles()`	Builds machine and reticle occupancy intervals, adding downtime, reservations, and already-fixed task intervals.
`CpModelBase.setRules()`	Invokes the 8 base constraint methods in the table below in order.
`LotSchedulerEngine.setCustomRules()`	Calls `ModelRules.qtRule(true)` to enforce Q-Time as a hard constraint.
`LotSchedulerEngine.setObjectives()`	Calls `ModelObjectives.objTotalMakeSpan()`, balancing overall makespan, per-machine makespans, and optional load-balancing terms.
`CpModelBase.solve()`	Treats `OPTIMAL` and `FEASIBLE` as solved. On fine-scheduling failure, `LotSchedulerEngine.run()` attempts to export `infeasible_cp_model.txt`.
`addHint()` / `addHintTotalMakeSpan()`	Before post-optimisation, fixes machine assignments with equalities while providing starts, ends, and durations only as hints. Overall and per-machine makespans cannot exceed the first-round solution.
`ModelObjectives.objTotalEndTime()`	Replaces the objective and re-solves. Currently `waferEnd` uses wafer count × start time; see the math table below.
Base Constraints (`engine/cp/ModelRules.java`)
Method	Description
`oneTaskExactlyOneMachine()`	Each pending task with valid assignment variables selects exactly one machine.
`taskPrecedencesMachine()`	Orders two tasks on the same machine by precedence variables, reserving changeover time when recipes differ.
`lotFlowSequence()`	Enforces prior-station pitch, transfer, and next-station pre-time requirements across adjacent steps of a lot.
`machineNonOverlap()`	Prevents overlap among occupancy intervals on the same machine.
`reticleNonOverlap()`	Prevents overlap among occupancy intervals on the same reticle.
`markLotRule()`	Bounds start time by the max of machine-reserved lot completion time and candidate machine release time.
`fixReticleSeq()`	Sorts eligible tasks by prior processing start time and constrains each successor to start after its predecessor ends.
`reticleBufferTime()`	Accounts for automated/manual transfer time and Iris time when a reticle is used across machines.
Stage 4: Solution Interpretation and Cross-Chunk Handoff `engine/lot/ModelSolutions.java`
Method	Description
`interpretSolutions()`	Runs lot-flow write-back, machine-task consolidation, reticle-task consolidation, and summary logging.
`interpretLotFlow()`	Processes only the current chunk's lots. Reads start/end times; when start time $\ge$ `planAhead`, calls `terminateLotTaskStep()` and updates indices.
`prepareMachineRelatedInfo()`	Reads assignment variables equal to 1, writes back the chosen machine, and adds the task to the machine's assigned list.
`prepareReticleRelatedInfo()`	Appends tasks with a reticle to the corresponding service-task list.
`processMachineAssignedTasks()` / `processReticleAssignedTasks()`	Sorts tasks, updates machine utilization, and converts scheduled tasks into occupancy intervals for later chunks.
`logSolutionStats()`	Logs overall makespan, sum of machine makespans, and sum of task end times.
`MainScheduler.unionTasks()`	Iterates assigned tasks across all machines and builds the next chunk's `preTasks` keyed by task name (lot ID + step index).
Stage 5: Result Write-Back `application/MainScheduler.java`
Method	Description
`new ResultsToDf(objLoader, orgTasks)`	Accepts the loader and tasks collected from successful chunks.
`schedulerRecordDetail(false)`	Generates `List<Map<String, Object>>` machine event details and writes them via `setAlgResultDf()`.
`setAlgUnschedulerReasonInfo()`	Writes back `objLoader.unschedulerReason` so callers can inspect unscheduled reasons.
`updateStatus(STATUS_FAILED, "排程执行失败")`	Updates status and logs on uncaught entry exceptions. A single chunk returning `false` does not directly trigger this branch.
---
Mathematical Model and Code Mapping
In the table below, $i$ denotes a task, $m$ a machine, and $M$ `objectLoader.machines.size()`. Verify time scaling against `ModelUtils.timeUnitAmplifying()`.
Model Symbol / Objective	Meaning	Code Location
$R + P + 0.01 \times (L_{\max} - L_{\min})$	Pre-batching minimizes sum of reticle assignments $R$, recipe assignments $P$, and weighted load spread. Omits $P$ when no recipe assignment variables exist.	`preprocess/ModelObjectives.setObjectives()`
$x_{im} \in {0,1}, \sum_m x_{im} = 1$	Whether task $i$ chooses machine $m$; fixed to 1 when single-candidate.	`ModelVariables.buildAssignment()`, `ModelRules.oneTaskExactlyOneMachine()`
$s_i + d_i = e_i$	Start plus processing duration equals end; constrains processing duration once a machine is chosen.	`buildStartEnd()`, `buildIntervalsPerResource()`
`NoOverlap`	Disjunctive interval sets per machine and per reticle.	`intervalsPerResources`, `intervalsPerReticles`
$Q_{\min} \le \Delta t \le Q_{\max} + \text{Buffer}$	Applied only to configured bounds; $\Delta t$ is the difference between corresponding job-in / job-out timestamps at two stations.	`qtRule(true)`, `addQtRuleConstraint()`
$C_m, C_{\max} = \max_m C_m$	Machine completion-time variables and their maximum.	`makeSpanMachine`, `makeSpan`
$\min M \times C_{\max} + \sum_m C_m$	First-round base objective. Adds global spread when load balancing is enabled, or sum of intra-group spreads per machine group.	`ModelObjectives.objTotalMakeSpan()`, `loadBalanceEqpGroup()`
$\min \sum_i w_i \times s_i$	Post-optimisation objective, where $w_i$ is wafer count. Example: 25 wafers, start 10, end 14 $\rightarrow$ contributes 250.	`ModelVariables.buildStartEnd()` → `waferEnd` → `objTotalEndTime()`
Reporting conventions: Logged `SUM_ENDTIME` sums end times $e_i$, so do not use it directly to verify the post-optimisation objective. `objQtViolation()` provides soft-penalty terms, whereas fine lot scheduling enters via `qtRule(true)`.
---
Key Business Rules
Small-lot interleaving: Level 1 searches for large lots only within level 1; levels 2–5 can look forward up to level 5. Inserted lots are marked visited to prevent duplicate scheduling.
Same-FOUP completion: `CHUNK_SIZE` caps the initial pick. If 2 lots are taken first and 1 same-FOUP lot remains, the chunk can contain 3 lots.
Low-WIP pulling: Levels 7–10 share a static counter `pullCount`; odd calls prioritize pulling and fall back to standard chunking if empty. Because this state persists across calls, verify isolation under concurrency.
Q-Time anchors: When untriggered, evaluated across In→In, In→Out, Out→In, and Out→Out; with existing `remainingQt`, only the end bound is checked. Job In is start minus pre-time; Job Out is end plus pitch.
Planning horizon: `planAhead` truncates candidate-machine filtering and solution interpretation, whereas `MAXIMUM_MAKE_SPAN` bounds time variables during modeling.
Post-optimisation failure: `run()` currently returns the second solve's status; if it fails, it does not automatically fall back to writing back the first feasible solution.
---
Configuration Items
`util/ModelConfig.java` is not included in this source bundle. "To be verified" indicates only the reference site is confirmed here; verify defaults and sources in the companion project.
Config Key	Default / Current Value	Description
`CHUNK_SIZE`	To be verified	Chunk size indexed by internal level.
`TIME_LIMITS` / `LOW_PRIORITY_TIME_LIMIT`	To be verified	Per-round solver time limit (seconds) for level $\le 6$ / level $> 6$.
`TOTAL_TIME_LIMITS`	To be verified	Elapsed budget from entry, checked before each chunk; cannot interrupt an in-flight solve.
`IS_INSERT_LARGET_LOTS`	To be verified	Large-lot interleaving toggle (original Java spelling preserved).
`LOWER_WAFER_LIMIT` / `UPPER_WAFER_LIMIT`	To be verified	Wafer thresholds for small ($\le$ lower) and large ($\ge$ upper) lots.
`CONSECUTIVE_SMALL_LOT_LIMIT`	To be verified	Max consecutive small lots for the same candidate machine.
`MAXIMUM_MAKE_SPAN`	To be verified	Time-axis upper bound, converted before modeling.
`IS_LOAD_BALANCE` / `IS_EQP_GROUP_LOAD_BALANCE`	To be verified	Enables load-balancing terms and whether computed per equipment group.
`QT_VIOLATIONS_NO_BUFFER_PENALTY` / `SUPER_BULLET_WAIT_PENALTY`	To be verified	Penalty weights in `objQtViolation()`.
`ENABLE_SOLVER_OUTPUT`	To be verified	CP-SAT search progress logging toggle.
`RETICLE_TRAIN_LOAD_BALANCE_WEIGHT`	`0.01`	Load-spread weight in `preprocess/ModelObjectives.java`.
`POST_OPTIMISE_ON`	`true`	Post-optimisation toggle in `lot/LotSchedulerEngine.java`.
---
Integration with Litho Master Scheduling
Once the caller populates `DataInterfaceStruct`, invoke the static entry point and read results/status back from the same object after completion.
```java
import com.litho.scheduler.application.MainScheduler;
import com.litho.scheduler.port.DataInterfaceStruct;

// dataItf already populated upstream with productLineData and planAhead
MainScheduler.mainScheduler(dataItf);
```
Integration Touchpoint	Alignment Between Design Doc and Current Source
Upstream data prep	Design covers lot routes, machine capabilities, run/reservation states, reticle matching, and Q-Time. Current entry reads `productLineData`; verify table reads, filtering, and field mapping in `ObjectLoader`.
Pre-batching → Fine scheduling	Both stages share `objLoader`, `lotSet`, and `preTasks`. Verify whether pre-batching fixes candidate machines for reticle-bearing steps as designed.
Fine scheduling → Downstream	`ResultsToDf` handles detail conversion. Write-back is confirmed here; DB persistence, messaging, and UI APIs are not implemented.
Build dependencies: Merge `src/main/java/com/litho/scheduler/` into the companion project and supply `domain`, `common`, `port`, `util`, `engine.preprocess.ModelPreprocess`, and `engine.preprocess.ModelVariables`, plus OR-Tools Java and native libraries, Lombok annotation processing, and SLF4J. No standalone build script is included in this directory.
---
Testing
Syntax parsing passed under JDK 21. Suggested cases after wiring dependencies (solving and API integration have not yet been run):
Test Scenario	Input / Action	Expected Result
Stratification & chunking	One fixed lot and one priority-2 lot each for Scanner, BARC, and other arrivals.	Assigned to levels 0, 2, 7, and 12 respectively.
Same-FOUP completion	Chunk size 2 with 1 remaining lot sharing the first chunk's FOUP.	Current chunk takes 3 lots; next chunk has no duplicates.
Machine uniqueness & mutex	Two tasks sharing one reticle, each with two candidate machines.	Each picks one machine; reticle intervals do not overlap.
Cross-machine reticle transfer	Predecessor fixed, successor fixed, and both pending.	Precedence direction, transfer gap, and pre/pitch signs match the reference model.
Q-Time boundary	Hard constraint with $\Delta t = Q_{\max} + \text{Buffer}$, then +1 time unit with all else feasible.	Boundary is feasible; +1 unit is infeasible.
Post-optimisation	Save round-1 machine assignments and completion times, then run round 2.	Assignments unchanged if feasible; overall/machine completion times non-increasing; objective matches wafer-weighted start time.
Horizon truncation	Set a task's start time equal to `planAhead`.	Enters `terminateLotTaskStep()`; flow and index updates match.
Failure handling	Simulate a single-chunk solve failure and an entry-level exception.	First skips chunk aggregation; second sets `STATUS_FAILED` and logs the exception.

