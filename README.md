[ReadMe.md](https://github.com/user-attachments/files/36973797/ReadMe.md)
# Litho 主排程算法 — 流程与函数说明

> 本文涵盖 Reticle 排程算法、Lot Step 机台分配模型及 Lot 细排程模型。
> 本文按 10 个 Java 文件的实际调用顺序，说明每个阶段的输入、输出、调用函数及其与数学模型的对应关系。文件路径相对于 `src/main/java/com/litho/scheduler/`。

## 目录

1. [一句话概述](#一句话概述)
2. [整体流程图](#整体流程图)
3. [各阶段详解与函数清单](#各阶段详解与函数清单)
4. [数学模型与代码对应表](#数学模型与代码对应表)
5. [关键业务规则](#关键业务规则)
6. [配置项](#配置项)
7. [与 Litho 主排程的接入](#与-litho-主排程的接入)
8. [测试](#测试)

---

## 一句话概述

将待排 Lot 按优先级和当前站点分层，逐批（Chunk）做 Reticle 预组批，再用 **OR-Tools CP-SAT** 决定每道工序在哪台机台、什么时间加工，将已排任务带入后续批次，最后回写机台事件明细和未排原因。

---

## 整体流程图

```text
MainScheduler.mainScheduler(dataItf)
        │
        ▼
阶段0  入参装载
        ObjectLoader(productLineData, planAhead)
        │
        ▼
阶段1  分层、排序、取批
        buildLotInternalLevel() → reorderingLotsInLevel()
        │
        ├── 按 objLoader.levelTable 遍历 Level
        │   └── 循环调用 getChunkLotList()，取空或超过总时限则结束本层
        │           │
        │           ▼
        │   阶段2  预组批
        │           ModelPreprocess.run()
        │           │
        │           ▼
        │   阶段3  Lot 细排程 LotSchedulerEngine.run()
        │           ① setIndexer() → setVariables()
        │           ② setRules() → setCustomRules()
        │           ③ setObjectives() → solve()
        │           ④ 首轮有解且开启二次优化 → 固定机台、限制完工时间、再求解
        │           │
        │           ▼
        │   阶段4  解解释与跨批衔接
        │           细排有解 → ModelSolutions.interpretSolutions()
        │           本批处理成功 → 收集 orgTasks，更新 preTasks
        │           返回取下一批
        ▼
阶段5  结果回写
        ResultsToDf.schedulerRecordDetail(false)
        ├── dataItf.setAlgResultDf(eqpEventDf)
        └── dataItf.setAlgUnschedulerReasonInfo(objLoader.unschedulerReason)
```

---

## 各阶段详解与函数清单

### 阶段0：模型入口与入参装载 `application/MainScheduler.java`

| 类.函数 | 说明 |
|---|---|
| `MainScheduler.mainScheduler(DataInterfaceStruct dataItf)` | 静态入口，返回类型为 `void`。从入口开始计时，结果写回同一个 `dataItf` |
| `new ObjectLoader(dataItf.productLineData, dataItf.planAhead)` | 装载生产线数据和计划窗口。后续通过 `lots`、`machines`、`reticles`、`levelTable` 访问排程对象和层级顺序 |
| `nullSignal()` | 首批 `preTasks` 传 `null`，CP 索引构造时将其转为空 Map |

### 阶段1：Lot 分层与取批 `application/MainScheduler.java`

| 函数 | 说明 |
|---|---|
| `buildLotInternalLevel()` | 创建 16 个内部 Level。固定 Lot 归入 0 层，其余按优先级和站点分流，映射见下表 |
| `rearrangeLevelLots()` | 按 `getMaxRemainQt()` 从小到大排序，再调用 `bundleLotsByReticle()` |
| `bundleLotsByReticle()` | 以同一 Reticle 首次出现的位置为准，把该组 Lot 排在一起。未指定 Reticle 的 Lot 单独保留 |
| `reorderingLotsInLevel()` | 对 1～5 层按首道工序的候选 Scanner 统计连续小片数 Lot，达到阈值后向后查找可插入的大 Lot |
| `getChunkLotList()` | 0 层一次取完；7～10 层交替尝试低 WIP 机台拉货；其余按层取批 |
| `getChunkLotsByLevel()` | 先取本层前 N 个 Lot，再通过 `getLotSameFoup()` 从剩余列表补入同 FOUP 的 Lot，并更新本层余量 |

| 原始优先级 p | Scanner 待准备 | BARC 当前站或命中代码中的特殊条件 | 其他来料 |
|---|---|---|---|
| 固定 Lot 或 p = 0 | 0 | 0 | 0 |
| p = 1～5 | p | p + 5 | p + 10 |

例如，优先级为 2 的三个 Lot 分别处于上述三种状态时，进入第 2、7、12 层。**实际取层顺序由 `levelTable` 决定**。设计中的 BARC 放货窗口计算、批次放货及落库不在这 10 个文件内。

### 阶段2：Reticle 预组批 `engine/preprocess/`

| 类.函数 | 说明 |
|---|---|
| `ModelPreprocess.run()` | 主流程传入装载器、单轮时限、本批 Lot 集合及历史任务。设计要求预组批结果供细排使用，具体固定机台的实现待补齐该类后核对 |
| `ModelIndex.buildIndex()` | 遍历本批 Lot 的工艺流程，通过 `buildTaskIdx()` 建立任务编号与 Step 的映射 |
| `buildReticleRequirementsIdx()` / `buildRecipeRequirementsIdx()` | 分别按 Reticle、Flow Recipe 汇总任务，跳过对应字段为空的记录 |
| `ModelObjectives.setObjectives()` | 通过 `MPSolver.objective()` 设置最小化目标，合并 Reticle 分配、Recipe 分配及机台负载差 |

### 阶段3：建模与求解 `engine/lot/LotSchedulerEngine.java` + `engine/cp/`

`LotSchedulerEngine` 继承 `CpModelBase`。基类负责建立模型及调用求解器，子类补充 QTime 硬约束和细排目标。

| 类.函数 | 说明 |
|---|---|
| `CpModelBase.setIndexer()` → `ModelIndex.buildIndex()` | 筛选本批任务，合并历史任务 `preTasks`，建立 Reticle 需求索引 |
| `ModelIndex.preTerminateSteps()` | 按机台当前完工时间、利用率及 QTime 规则筛选候选机台。无机台可用时记录 `TIME_LIMIT_POSTPROCESS`，调用 `cleanUpFlow()` 截断流程 |
| `CpModelBase.setVariables()` → `ModelVariables.buildVariables(0)` | 创建分配、开始、结束、时长、先后顺序及机台完工时间变量 |
| `buildIntervalsPerResource()` / `buildIntervalsPerReticles()` | 建立机台、Reticle 占用区间，加入停机、预留和已经固定的任务区间 |
| `CpModelBase.setRules()` | 依次调用下表中的 8 个基础约束函数 |
| `LotSchedulerEngine.setCustomRules()` | 调用 `ModelRules.qtRule(true)`，按硬约束处理 QTime |
| `LotSchedulerEngine.setObjectives()` | 调用 `ModelObjectives.objTotalMakeSpan()`，兼顾整体完工时间、各机台完工时间及可选负载均衡项 |
| `CpModelBase.solve()` | `OPTIMAL`、`FEASIBLE` 视为有解。细排求解返回失败时，`LotSchedulerEngine.run()` 尝试导出 `infeasible_cp_model.txt` |
| `addHint()` / `addHintTotalMakeSpan()` | 二次优化前用等式固定机台分配，开始、结束和时长仅给提示值。整体及各机台完工时间均不得超过首轮解 |
| `ModelObjectives.objTotalEndTime()` | 替换目标后再次求解。当前 `waferEnd` 使用 **片数 × 开始时间**，详见数学模型表 |

**基础约束清单**（`engine/cp/ModelRules.java`）

| 函数 | 说明 |
|---|---|
| `oneTaskExactlyOneMachine()` | 每个有有效分配变量的待排任务恰好选择一台机台 |
| `taskPrecedencesMachine()` | 同机台的两个任务按先后变量排序，Recipe 不匹配时预留切换时间 |
| `lotFlowSequence()` | 同一 Lot 相邻工序满足前站 Pitch、搬送及后站 Pre 时间要求 |
| `machineNonOverlap()` | 同一机台上的占用区间不重叠 |
| `reticleNonOverlap()` | 同一 Reticle 的占用区间不重叠 |
| `markLotRule()` | 按机台预约 Lot 完工时间与候选机台释放时间中的较大值限制开工 |
| `fixReticleSeq()` | 对符合条件的任务按上次加工开始时间排序，约束后一个任务在前一个任务结束后开工 |
| `reticleBufferTime()` | 同一 Reticle 跨机台使用时考虑自动或人工搬送时间及 Iris 时间 |

### 阶段4：解解释与跨批衔接 `engine/lot/ModelSolutions.java`

| 函数 | 说明 |
|---|---|
| `interpretSolutions()` | 依次执行 Lot 流程回写、机台任务整理、Reticle 任务整理和统计日志 |
| `interpretLotFlow()` | 仅处理本批 Lot。读取开始、结束时间，开始时间达到或超过 `planAhead` 时调用 `terminateLotTaskStep()` 并更新索引 |
| `prepareMachineRelatedInfo()` | 读取取值为 1 的分配变量，回写选中机台，将任务加入机台已分配列表 |
| `prepareReticleRelatedInfo()` | 有 Reticle 时将任务加入对应的服务任务列表 |
| `processMachineAssignedTasks()` / `processReticleAssignedTasks()` | 对任务排序，更新机台利用率并将已排任务转为后续批次的占用区间 |
| `logSolutionStats()` | 输出整体 Makespan、各机台 Makespan 之和、任务结束时间之和 |
| `MainScheduler.unionTasks()` | 遍历全部机台的已分配任务，以 Lot ID 和步骤序号组成的任务名为键生成下一批 `preTasks` |

### 阶段5：结果回写 `application/MainScheduler.java`

| 函数 | 说明 |
|---|---|
| `new ResultsToDf(objLoader, orgTasks)` | 传入排程对象和各成功批次收集的任务 |
| `schedulerRecordDetail(false)` | 生成机台事件明细 `List<Map<String, Object>>`，由 `setAlgResultDf()` 写回 |
| `setAlgUnschedulerReasonInfo()` | 写回 `objLoader.unschedulerReason`，供调用方查看未排原因 |
| `updateStatus(STATUS_FAILED, "排程执行失败")` | 主入口捕获异常时更新状态并记录日志。单批返回 `false` 不会直接触发此分支 |

---

## 数学模型与代码对应表

下表用 i 表示任务、m 表示机台、M 表示 `objectLoader.machines.size()`。时间量需按 `ModelUtils.timeUnitAmplifying()` 的换算口径核对。

| 模型符号 / 目标 | 含义 | 代码位置 |
|---|---|---|
| R + P + 0.01 × (Lmax − Lmin) | 预组批最小化 Reticle 分配变量之和 R、Recipe 分配变量之和 P 和负载极差加权项。无 Recipe 分配变量时略去 P | `preprocess/ModelObjectives.setObjectives()` |
| xᵢₘ ∈ {0,1}，Σₘ xᵢₘ = 1 | 任务 i 是否选择机台 m，单候选时直接固定为 1 | `ModelVariables.buildAssignment()`、`ModelRules.oneTaskExactlyOneMachine()` |
| sᵢ + dᵢ = eᵢ | 开始时间加加工时长等于结束时间，选中机台后约束其加工时长 | `buildStartEnd()`、`buildIntervalsPerResource()` |
| NoOverlap | 机台和 Reticle 分别建立互斥区间集合 | `intervalsPerResources`、`intervalsPerReticles` |
| Qmin ≤ Δt ≤ Qmax + Buffer | 仅对已配置的上下界加约束。Δt 取两站对应 Job In / Job Out 时点之差 | `qtRule(true)`、`addQtRuleConstraint()` |
| Cₘ，Cmax = maxₘ Cₘ | 机台完工时间变量及其最大值 | `makeSpanMachine`、`makeSpan` |
| min M × Cmax + Σₘ Cₘ | 首轮基础目标。打开负载均衡后加全局极差，或加各机台组内极差之和 | `ModelObjectives.objTotalMakeSpan()`、`loadBalanceEqpGroup()` |
| min Σᵢ wᵢ × sᵢ | 二次优化目标，wᵢ 为 Wafer Count。例：25 片、开始时间 10、结束时间 14，该任务贡献 250 | `ModelVariables.buildStartEnd()` → `waferEnd` → `objTotalEndTime()` |

**统计口径**：日志 `SUM_ENDTIME` 累加的是结束时间 eᵢ，不能用它直接校验二次优化目标。`objQtViolation()` 提供软约束罚分目标，本批 Lot 细排入口选择的是 `qtRule(true)`。

---

## 关键业务规则

1. **小 Lot 穿插**：1 层只在本层找大 Lot；2～5 层可向后找到第 5 层。插入后标记已遍历，避免后续重复排入。
2. **同 FOUP 补齐**：`CHUNK_SIZE` 限制初次选取数量。若先取 2 个 Lot，余量中还有 1 个同 FOUP 的 Lot，实际该批可包含 3 个。
3. **低 WIP 拉货**：7～10 层共用静态计数器 `pullCount`，奇数次优先尝试拉货，未取到则回到普通取批。该计数器跨调用保留，并发执行时需核对隔离要求。
4. **QTime 起止点**：未触发时按 In→In、In→Out、Out→In、Out→Out 四种组合计算；已有 `remainingQt` 时只校验终点。当前 Job In 取开始时间减 Pre，Job Out 取结束时间加 Pitch。
5. **计划窗口**：`planAhead` 用于候选机台筛选和解解释阶段的截断，`MAXIMUM_MAKE_SPAN` 用于建模时设置时间变量上界，两者用途不同。
6. **二次求解失败**：当前 `run()` 使用第二次求解的返回值。若第二次失败，不会自动使用第一次的可行解进行回写。

---

## 配置项

`util/ModelConfig.java` 未包含在本次源码中。表中“待核对”表示当前文件只能确认引用位置，默认值和配置来源需以配套工程为准。

| 配置项 | 默认 / 当前值 | 说明 |
|---|---|---|
| `CHUNK_SIZE` | 待核对 | 按内部 Level 下标取批量 |
| `TIME_LIMITS` / `LOW_PRIORITY_TIME_LIMIT` | 待核对 | Level ≤ 6 / Level > 6 的单轮求解时限，单位秒 |
| `TOTAL_TIME_LIMITS` | 待核对 | 从主入口开始计时，每次取批前检查，无法中断已经开始的求解 |
| `IS_INSERT_LARGET_LOTS` | 待核对 | 大 Lot 穿插开关，名称保留 Java 原拼写 |
| `LOWER_WAFER_LIMIT` / `UPPER_WAFER_LIMIT` | 待核对 | 片数 ≤ 下限判为小 Lot，≥ 上限判为大 Lot |
| `CONSECUTIVE_SMALL_LOT_LIMIT` | 待核对 | 同一候选机台连续小 Lot 数量阈值 |
| `MAXIMUM_MAKE_SPAN` | 待核对 | 求解时间轴上界，建模前换算单位 |
| `IS_LOAD_BALANCE` / `IS_EQP_GROUP_LOAD_BALANCE` | 待核对 | 是否加入负载均衡项，以及是否按机台组计算 |
| `QT_VIOLATIONS_NO_BUFFER_PENALTY` / `SUPER_BULLET_WAIT_PENALTY` | 待核对 | `objQtViolation()` 中的罚分权重 |
| `ENABLE_SOLVER_OUTPUT` | 待核对 | CP-SAT 搜索过程日志开关 |
| `RETICLE_TRAIN_LOAD_BALANCE_WEIGHT` | `0.01` | `preprocess/ModelObjectives.java` 中的负载极差权重 |
| `POST_OPTIMISE_ON` | `true` | `lot/LotSchedulerEngine.java` 中的二次优化开关 |

---

## 与 Litho 主排程的接入

调用方准备好 `DataInterfaceStruct` 后，调用以下静态方法。方法执行结束后，从原对象读取结果及状态。

```java
import com.litho.scheduler.application.MainScheduler;
import com.litho.scheduler.port.DataInterfaceStruct;

// dataItf 已由上游填好 productLineData 和 planAhead
MainScheduler.mainScheduler(dataItf);
```

| 接入环节 | 设计文档与当前源码的对应关系 |
|---|---|
| 上游数据准备 | 设计文档涉及 Lot 工艺路线、机台能力、运行和预约状态、Reticle 匹配、QTime 等。当前入口从 `productLineData` 接收数据，具体取表、过滤和字段转换需核对 `ObjectLoader` |
| 预组批 → 细排 | 两阶段共用 `objLoader`、`lotSet`、`preTasks`。核对预组批结果是否按设计固定带 Reticle 工序的候选机台 |
| 细排 → 下游 | `ResultsToDf` 负责明细转换。当前文件可确认结果回写，未提供数据库写入、消息发布或 UI 接口实现 |

**工程依赖**：将 `src/main/java/com/litho/scheduler/` 合入配套工程，补齐 `domain`、`common`、`port`、`util`、`engine.preprocess.ModelPreprocess`、`engine.preprocess.ModelVariables` 等依赖。工程还需提供 OR-Tools Java 及本地库、Lombok 注解处理和 SLF4J。当前目录未提供独立构建脚本。

---

## 测试

已通过 JDK 21 语法解析。以下为补齐工程依赖后的建议用例，尚未执行求解或接口联调。

| 测试场景 | 输入 / 操作 | 预期结果 |
|---|---|---|
| 分层与取批 | 固定 Lot、优先级 2 的 Scanner / BARC / 其他来料各一个 | 分别进入 0、2、7、12 层 |
| 同 FOUP 补齐 | 批量 2，余量中有一个与首批同 FOUP 的 Lot | 本批取 3 个，下一批不重复 |
| 机台唯一性与资源互斥 | 两个任务共用一张 Reticle，各有两台候选机台 | 每个任务只选一台，Reticle 占用区间无重叠 |
| 跨机台 Reticle 搬送 | 分别构造前一任务已固定、后一任务已固定、两任务均待排的场景 | 对照原模型逐项核验先后方向、搬送间隔及 Pre / Pitch 符号 |
| QTime 边界 | 硬约束下固定 Δt 为 Qmax + Buffer，再增加一个求解时间单位，其他条件均可行 | 边界值允许，超出后该排法不可行 |
| 二次优化 | 保存首轮机台分配和各机台完工时间，再运行第二轮 | 第二轮有解时分配不变，整体及各机台完工时间不增加，按片数加权开始时间复算目标 |
| 计划窗口截断 | 令任务开始时间恰好等于 `planAhead` | 进入 `terminateLotTaskStep()` 分支，核对流程及索引更新 |
| 失败处理 | 分别模拟单批求解失败和主入口异常 | 前者跳过本批汇总，后者更新 `STATUS_FAILED` 并记录异常 |
