[README.md](https://github.com/user-attachments/files/37010128/README.md)
# Stacking Bond Scheduling Algorithm — Workflow and Function Guide

> Corresponds to the Stacking Bond section (RFP 2.1.5) of the design document *GTX FSO Project Design Specification - Litho - V0.1*.
> This document explains the overall execution flow of the algorithm, the functions invoked at each stage, and the mapping between the code and the mathematical model.

## Table of Contents

1. [One-Line Summary](#one-line-summary)
2. [Overall Flowchart](#overall-flowchart)
3. [Stage-by-Stage Details and Function Inventory](#stage-by-stage-details-and-function-inventory)
4. [Mathematical Model and Code Mapping](#mathematical-model-and-code-mapping)
5. [Key Business Rules](#key-business-rules)
6. [Configuration Items](#configuration-items)
7. [Integration with Litho Master Scheduling](#integration-with-litho-master-scheduling)
8. [Testing](#testing)

---

## One-Line Summary

Assigns each lot's **Stacking Bond Group** (a multi-layer process segment requiring continuous processing on the same machine) to candidate machines at its first binding station to achieve **Load Balance** across machines over the next $T$ days ($T = \max(30, \max \text{CT})$, with no upper limit). Result rows (without intermediate staging tables) are generated directly in the row shape of the two UI display tables during solution interpretation, and persisted to `UI_STACKING_BOND_DAY_LOAD` / `UI_STACKING_BOND_BIND_DETAIL` based on the `stacking.bond.result.mode` toggle (`direct` = persisted directly inside the algorithm; `message` = published as a message and persisted by an `fso-job` listener; persistence is unified in `StackingBondUiTableWriter`, which only populates supplementary columns). Rows with status `"decision"` are fed into the Litho master scheduler as runpath constraints.

---

## Overall Flowchart

```text
AlgorithmTaskExecutor (Scheduled job / manual trigger, auto-routed by @Model("stackingBond"))
        │
        ▼
┌─ Stage 0  Model Entry Point ──────────────────────────────────────┐
│ StackingBondModel.run(TaskInfo)                                   │
│   ① Initialize MDC / DataManager session (LithoSchedulingModel    │
│      template)                                                    │
│   ② input = preprocessor.build(taskInfo, dm)   ← Preprocessing    │
│   ③ schedulingTime fallback (date anchor, not persisted)          │
│   ④ objectLoader = StackingBondScheduler.mainScheduler(input)     │
│   ⑤ Verify input.status == SUCCESS; on failure → Abnormal         │
│   ⑥ Persist result rows by stacking.bond.result.mode toggle:      │
│      direct → uiTableWriter.write (same tx writes both UI tables) │
│      message (default) → publish result message (fso-job listens) │
└───────────────────────────────────────────────────────────────────┘
        │④
        ▼
┌─ Stage 1  Input Loading ──────────────────────────────────────────┐
│ StackingBondScheduler.mainScheduler(input)                        │
│   StackingBondObjectLoader(input)  ← All normalization in ctor    │
│     · normalizeHorizon()      Horizon floor 30 (no upper limit)   │
│     · loadGroups()            Iterate groups per lot              │
│        · Candidate eqps taken directly from preprocessing         │
│          (group.candidateEqps)                                    │
│        · Bound group candidates shrink to [boundEqp] (added if    │
│          not present in candidates)                               │
│        · Aggregate group daily wafer counts (cross-day splitting  │
│          already handled by preprocessing)                        │
│     · loadFreeLayers()        Iterate free layers per lot (same)  │
│     · addCandidateEqps()      Add candidates to eqp set (keeps    │
│                               L_jt dense)                         │
│     · toIntPcs()              Defensive integer rounding (floor)  │
└───────────────────────────────────────────────────────────────────┘
        │
        ▼
┌─ Stage 2  MIP Modeling + 3-Round Lexicographic Solve ─────────────┐
│ StackingBondEngine.run()                                          │
│   createSolver()          Create MPSolver: SCIP first, fallback   │
│                           to CBC                                  │
│   setIndexer()            ModelIndex.buildIndex() (days / bounds) │
│   (Both groups & freeLayers empty → short-circuit return success) │
│   setVariables()          ModelVariables.buildVariables()         │
│   setRules()              Three constraints in ModelRules         │
│   setObjectives()         Instantiate ModelObjectives             │
│   buildObjectiveAux()     min/max linearization auxiliary rules   │
│                                                                   │
│   Round1  O1 Overall Line Load Balance:                           │
│     objOverallBalance() → solveRound("round1")                    │
│     o1UpperBoundConstraint(o1*)  ← Fix optimal O1 upper bound     │
│   Round2  O2 Peak Load:                                           │
│     objPeakLoad() → solveRound("round2")                          │
│     o2UpperBoundConstraint(o2*)                                   │
│   Round3  O3 Daily Load Balance:                                  │
│     objDailyBalance() → solveRound("round3")                      │
│   (Round 2/3 failure → roll back to previous round's solution)    │
│   ModelSolutions.interpretSolutions()  ← Stage 3                  │
└───────────────────────────────────────────────────────────────────┘
        │
        ▼
┌─ Stage 3  Solution Interpretation (X/Y → UI Row-Shaped DTOs) ─────┐
│ ModelSolutions.interpretSolutions()                               │
│   interpretAssignments()    Write X/Y values back to assignedEqp  │
│   buildBondRows()           StackingBondDayLoadRow (=DAY_LOAD)    │
│      One row per (eqp, equal-load segment): aggregate (eqp, day)  │
│      across lots → merge adjacent equal-load days;                │
│      HAS_NEW_SEGMENT marks segment start                          │
│      Status rules groupStatusMap():                               │
│        Bound eqp               → bound                            │
│        Earliest unbound group  → decision (only runpath source)   │
│        Other unbound groups    → pending (projected load display) │
│        Free layer              → free                             │
│   buildLoadRows()           StackingBondBindRow (=BIND_DETAIL)    │
│      One row per (segment, eqp): primary/projected + candidates   │
│   logSolutionStats()        Log actual O1/O2/O3 values            │
└───────────────────────────────────────────────────────────────────┘
```

---

## Stage-by-Stage Details and Function Inventory

### Stage 0: Model Entry Point `model/StackingBondModel.java`

| Method | Description |
|---|---|
| `run(TaskInfo)` | The sole external entry point. Implements `OrtoolsModel` and is automatically routed by `AlgorithmTaskExecutor` via `@Model("stackingBond")`, with no changes needed to the executor. Returns `Abnormal` when `taskInfo` is `null`. |
| *(inside `run`)* `preprocessor.build(taskInfo, dm)` | Invokes preprocessing to build input data (see `StackingBondPreprocessorImpl`, implemented in 5 steps). |
| *(inside `run`)* Result persistence | Controlled by `stacking.bond.result.mode`: `direct` → `uiTableWriter.write(message)` (writes both UI tables in one transaction); `message` (default) → `messageBuffer.publishMessage(message, errorHandler)` for `fso-job` to listen and persist (see Stage 4). |
| *(inside `run`)* MDC / `DataManager` setup & cleanup | Uses the exact same session-management template as `LithoSchedulingModel.run`. |

### Stage 1: Input Loading `port/StackingBondObjectLoader.java` + `application/StackingBondScheduler.java`

| Class.Method | Description |
|---|---|
| `StackingBondScheduler.mainScheduler(input)` | Static entry point: creates `ObjectLoader` → creates `Engine` → runs `engine.run()`. On solve failure, sets `input.status` to `FAILED` and returns the loader (including result-row containers). |
| `StackingBondObjectLoader(...)` *(constructor)* | Performs all normalization. |
| `normalizeHorizon(int)` | Horizon floor fallback: values $< 30$ are floored to $30$, with no upper limit ($T = \max(30, \max \text{CT})$). |
| `loadGroups(lot)` | Per group: takes preprocessing-supplied candidates → shrinks/adds bound eqp → aggregates daily wafer counts (different layers of the same lot are never processed on the same day; counts are mapped directly by day with warnings on same-day conflicts). Drops groups with empty candidates or no positive wafer-count days and logs a warning. |
| `loadFreeLayers(lot)` | Isomorphic handling for free layers. |
| *(removed)* | Group candidate machines are supplied directly by preprocessing (`StackingBondGroupInput.candidateEqps`) instead of intersecting layer candidates. |
| `addCandidateEqps(candidates)` | Adds candidates to the global machine set `eqpIds` so load objectives are computed over all machines. |
| `toIntPcs(double)` | Wafer-count rounding (preprocessing already splits integers via cumulative floor by occupancy ratio with remainder assigned to the last day; this acts as a fallback). |

> **Input objects (`port/StackingBondInputData` and 5 related classes)**: `dayWaferCounts` (`day -> wafer count`) is the complete output of preprocessing Step 1 time bucketing (including cross-day splitting), and `dayReticleId` (`day -> reticle used on that day`) is bucketed alongside wafer counts. The algorithm engine contains **zero time-projection logic**. For preprocessing responsibilities (bindable-machine determination, CT calculation, time bucketing), see the `StackingBondPreprocessor` interface Javadoc and `StackingBondPreprocessorImpl`.

### Stage 2: Modeling and Solving `engine/StackingBondEngine.java` + `engine/mip/` Four Components

**Engine Pipeline**

| Method | Description |
|---|---|
| `run()` | Main pipeline: create solver → build four modeling components → run 3-round lexicographic solve → interpret solution. |
| `createSolver()` | `MPSolver.createSolver(STACKING_BOND_SOLVER)`; prefers SCIP, falls back to CBC, and sets `FAILED` if neither is available. |
| `setIndexer()` / `setVariables()` / `setRules()` / `setObjectives()` | Instantiates the four components (mirrors the `CpModelBase` pipeline structure in Litho, built on `MPSolver`). |
| `solveRound(roundName)` | Single-round solve: `setTimeLimit(min(perRoundLimit 20s, remainingBudget 60s))` → `solver.solve()`. Treats `OPTIMAL`/`FEASIBLE` as success and snapshots variable values; `INFEASIBLE`/`UNKNOWN` returns failure. |
| `snapshotSolution()` | Snapshots variable values from the latest successful solve (failed rounds do not clear it, ensuring interpretation always uses a valid solution). |
| `remainingBudgetSeconds()` | Remaining seconds in the total budget `STACKING_BOND_TOTAL_TIME_LIMITS`. |

**`ModelIndex.buildIndex()`**: Machine set, group/freeLayer lists, day array `days[0..T-1]`, and load upper bound `maxLoadBound = totalWafers + 1`.

**`ModelVariables.buildVariables()`** (all variables):

| Method | Variable | Key | Description |
|---|---|---|---|
| `buildXVars()` | $X_{ikj}$ (Bool) | `lotId,groupId,eqpId` | Unbound group × candidate machine; **for bound groups, the single candidate is fixed via constraint $X = 1$** (design doc Constraint 4). |
| `buildYVars()` | $Y_{ilj}$ (Bool) | `lotId,layerId,eqpId` | Free layer × candidate machine. |
| `buildLVars()` | $L_{ijt}$ (Int $[0, \text{ub}]$) | `lotId,eqpId,t` | **Sparse**: created only for $(i,j,t)$ with positive coefficient. |
| `buildLJtVars()` | $L_{jt}$ (Int) | `eqpId,t` | **Dense**: all machines × all days (idle machines contribute $0$ to min/max). |
| `buildAuxVars()` | `o1Max`, `o1Min`, `peak`, `dayMax[t]`, `dayMin[t]` | — | Auxiliary variables for objective linearization. |

**`ModelRules`** (constraints; since `MPSolver` has no `addExactlyOne`/`addImplication`, expressed via `MPConstraint`):

| Method | Mathematical Expression | Implementation |
|---|---|---|
| `oneGroupExactlyOneEqp()` | $\sum_j X_{ikj} = 1$ | `makeConstraint(1, 1)` + `setCoefficient(x, 1)` for each candidate. |
| `oneFreeLayerExactlyOneEqp()` | $\sum_j Y_{ilj} = 1$ | Same as above for $Y$. |
| `loadDefinition()` | $L_{ijt} = \sum \text{WaferCount} \cdot X + \sum \text{WaferCount} \cdot Y$; $L_{jt} = \sum_i L_{ijt}$ | `makeConstraint(0, 0)` equality; $(j,t)$ with no contributors fixes $L_{jt} = 0$ to prevent free variables. |

**`ModelObjectives`** (3-round objectives + upper-bound constraints):

| Method | Objective Expression | Description |
|---|---|---|
| `buildObjectiveAux()` | $\text{o1Max} \ge \sum_t L_{jt} \;\forall j$; $\text{o1Min} \le \sum_t L_{jt} \;\forall j$; $\text{peak} \ge L_{jt}$; $\text{dayMax}[t] \ge L_{jt}$; $\text{dayMin}[t] \le L_{jt}$ | min/max linearization, built once. |
| `objOverallBalance()` | **O1** $= \min (\text{o1Max} - \text{o1Min})$ | Calls `objective().clear()` and resets coefficients (`MPSolver` objective is reusable). |
| `objPeakLoad()` | **O2** $= \min \text{peak}$ | |
| `objDailyBalance()` | **O3** $= \min \sum_t (\text{dayMax}[t] - \text{dayMin}[t])$ | |
| `o1UpperBoundConstraint(ub)` | $(\text{o1Max} - \text{o1Min}) \le o_1^*$ | Locks Round 1 optimal bound for lexicographic ordering. |
| `o2UpperBoundConstraint(ub)` | $\text{peak} \le o_2^*$ | Locks Round 2 optimal bound. |

### Stage 3: Solution Interpretation `engine/ModelSolutions.java`

| Method | Description |
|---|---|
| `interpretSolutions()` | Entry point: assignment write-back → main table rows → load rows → summary stats log. |
| `interpretAssignments()` | Iterates `xVars`/`yVars`; `solutionValue() > 0.5` is treated as `1`, writing back `assignedEqpByGroup`/`assignedEqpByFreeLayer`. |
| `groupStatusMap()` | Status assignment rules (see flowchart above). |
| `buildBondRows()` | One row per (eqp, equal-load segment), shaped as `UI_STACKING_BOND_DAY_LOAD`: aggregates (eqp, day) load across lots → merges adjacent equal-load days; `HAS_NEW_SEGMENT` marks the start of each segment. |
| `buildLoadRows()` | One row per (segment, eqp), shaped as `UI_STACKING_BOND_BIND_DETAIL`: primary/projected machine row (carrying segment load) + remaining candidate machine rows; `startTime`/`endTime` = segment processing start/end times; `status` stored as English code. |
| `anchorDate()` | Date anchor = midnight of the input `schedulingTime` date (defaults to current time). |
| `logSolutionStats()` | Recomputes actual O1/O2/O3 values from the dense $L_{jt}$ solution and logs them. |

### Stage 4: Result Persistence `application/StackingBondUiTableWriter.java`

The two intermediate algorithm result tables (`RESULT_STACKING_BOND` / `RESULT_STACKING_BOND_LOAD`) have been retired. Result rows are generated directly in the UI display table row shape by `ModelSolutions` in Stage 3, so **no transformation is performed on the persistence side**.

| Method | Description |
|---|---|
| `write(message)` | `@Transactional(rollbackFor = Exception.class)`; only fills supplementary columns (`SCHEDULING_TIME`, `STAGE`/`STEP` from message lot metadata, audit fields), then deletes by `SCHEDULING_TIME` and inserts. Includes empty-list guard. |
| Mode 1 (`direct`) | `stacking.bond.result.mode=direct`: invoked directly inside the algorithm model (algorithm module may depend on `fso-commons` mappers). |
| Mode 2 (`message`, default) | Algorithm publishes a result message; `fso-job`'s `MergeStackingBondUiListener` simply delegates to `uiTableWriter.write(message)`. |

---

## Mathematical Model and Code Mapping

| Design Doc Symbol | Meaning | Code Location |
|---|---|---|
| $i, k, l, m, j, t$ | Lot / group / free layer / layer in group / Eqp / Day | `StackingBondGroupKey`, `StackingBondFreeLayerKey`, layer input, `eqpIds`, `days[]` |
| $T = \max(30, \max \text{CT})$ | Planning horizon | `StackingBondInputData.horizonDays` (computed in preprocessing, no upper limit) → `ObjectLoader.normalizeHorizon` floor |
| $\text{CycleTime}_{ikm}$ / `StackRemain` / `FreeCT` / `FreeRemain` | CT and remaining CT | `StackingBondLayerInput.cycleTimeMinutes/remainCtMinutes`, `FreeLayerInput` (same shape) |
| $\text{WaferCount}_{ikmt}$ (cross-day split) | Wafer counts per day | `dayWaferCounts` (from preprocessing) → `ObjectLoader.groupDayWafer/freeLayerDayWafer` |
| $X_{ikj}$ | Group machine assignment | `ModelVariables.buildXVars()`, key `lotId,groupId,eqpId` |
| $Y_{ilj}$ | Free layer machine assignment | `ModelVariables.buildYVars()` |
| $L_{ijt}$ / $L_{jt}$ | Lot daily load / machine daily load | `buildLVars()` (sparse) / `buildLJtVars()` (dense); equality in `ModelRules.loadDefinition()` |
| Constraint ① $\sum X = 1$ / ② $\sum Y = 1$ | Assignment uniqueness | `ModelRules.oneGroupExactlyOneEqp()` / `oneFreeLayerExactlyOneEqp()` |
| Constraint ④ Bound $X_{ikj_0} = 1$ | Fix bound groups | `makeConstraint(1, 1)` on bound groups inside `ModelVariables.buildXVars()` |
| O1 / O2 / O3 | Overall / peak / daily load balance | `ModelObjectives.objOverallBalance/objPeakLoad/objDailyBalance`; 3-round solve in `StackingBondEngine.run()` |
| Output (earliest decision group to runpath) | Current decision row | `ModelSolutions.groupStatusMap()` + `UI_STACKING_BOND_BIND_DETAIL.STATUS='decision' AND IS_PRIMARY=1` |

---

## Key Business Rules

1. **Bindable machines** *(preprocessing responsibility, interface defined)*:
   - First layer: query `LITHO_RETICLE_FIRST_LAYER_USER_CONFIG` $\cap$ `RUNPATH`.
   - Non-first layer: query `LOT_VERTICAL_CONTROL` (**if no bound machine matches, output the layer as a free layer**; it still follows the in-group free-layer `PRE_TOOL` rule and is no longer merged into the group segment).
   - Free layer: two separate rules for `PS` / `SN`.
   - In-group free layer: query `LITHO_PE_SETUP_RUNPATH_CONFIG` by `PRE_TOOL` + `PARA_ENABLE`.
2. **Cross-day splitting**: When CT spans multiple days, wafer counts are split by each day's occupancy ratio using **cumulative floor rounding with the remainder assigned to the last day** (integer wafer counts preserving the exact total; the engine performs no scaling).
3. **Derived machine universe**: `eqpIds` is the union of candidate machines across all groups and free layers (not passed in separately). $L_{jt}$ is built densely over this universe so idle machines participate in `max`/`min` with load $0$.
4. **At most one `"decision"` per lot**: The first unbound group in input order (process order). If all groups are already bound, no `"decision"` row is emitted for that lot.
5. **Lexicographic fault tolerance**: Rounds 2 and 3 are theoretically always feasible (bounded by the previous round's incumbent). If a failure still occurs, the solver rolls back to the previous round's solution and proceeds to persistence.
6. **Solver timeout**: Rounds ending in `FEASIBLE` (time limit reached before proving optimality) still pass their incumbent value as the upper bound, ensuring subsequent rounds remain feasible.

---

## Configuration Items

### Environment Variables (`common/StackingBondConfig.java`)

| Environment Variable | Default | Description |
|---|---|---|
| `STACKING_BOND_SOLVER` | `SCIP` | MIP backend (alternative: `CBC`) |
| `STACKING_BOND_TIME_LIMITS` | `20` | Per-round solve time limit (seconds) |
| `STACKING_BOND_TOTAL_TIME_LIMITS` | `60` | Total time budget across all 3 rounds (seconds) |
| *(no upper-limit config)* | — | Horizon $T = \max(30, \max \text{CT})$: only has a floor of `30` (`STACKING_BOND_MIN_HORIZON` constant), no upper limit |

### Spring Configuration (`fso-starter` `application-*.yml`)

- `stacking.bond.result.mode`:
  - `direct`: write both UI tables directly inside the algorithm module.
  - `message` *(default)*: publish a result message for `fso-job` to listen and persist.

---

## Integration with Litho Master Scheduling

- **Integration point**: `fso-model/.../data/litho/runpath/RunPathData.getData()` (currently a stub).
- **Contract**: During preprocessing, query rows from `UI_STACKING_BOND_BIND_DETAIL` where `STATUS='decision' AND IS_PRIMARY=1 AND IS_DELETE=0 AND MODEL_VERSION=<current version>`, and map them into runpath candidate-machine constraints fed to Litho scheduling.
- This algorithm module does not modify `RunPathData`; it only documents this contract (see `StackingBondPreprocessor` Javadoc).

---

## Testing

The repository currently has no unit tests for `stackingbond` (offline `mvn` builds cannot access the internal private Maven repository). Local verification uses IDE static diagnostics plus internal CI builds.

### Test Endpoints (`fso-web` `TestController`)

| Endpoint | Description |
|---|---|
| `POST /fso/test/stackingBond` | Runs preprocessing only; returns `StackingBondInputData`. |
| `POST /fso/test/stackingBond/full` | Runs preprocessing + MIP solve; returns `bondRows` / `loadRows` (does not write UI tables). |
| `POST /fso/test/setRunPath` | Sets the in-process runpath cache (request body is `List<RunPathData>`). |

**Common parameters**: `capability` (default `Y-RSM-FE`), `model` (default `stackingBond`), `scene` (default `default`).

- `/fso/test/stackingBond` also accepts `lotId`; if supplied, returns preprocessing output only for that lot.
- `/fso/test/stackingBond/full` also accepts `includeInput=true` to include preprocessing input in the response.
- Runpath data can either be pre-loaded via `/fso/test/setRunPath` or passed directly in the request body as `List<RunPathData>`. When empty, layers within 20 steps cannot obtain candidate machines and will be skipped.

**Example**:

```bash
curl -X POST 'http://localhost:8080/fso/test/stackingBond/full?capability=Y-RSM-FE&includeInput=true' \
  -H 'Content-Type: application/json' \
  -d '[{"product":"P1","productVersion":"V1","plan":"PLAN1","planVersion":"V1","stepId":"S1","stepSeq":"10","eqpId":"E1","capability":"Y-RSM-FE"}]'
```

**Response fields**: `status`, `modelVersion`, `schedulingTime`, `horizonDays`, `bondRows`, `loadRows`, plus `input` when `includeInput=true`.
