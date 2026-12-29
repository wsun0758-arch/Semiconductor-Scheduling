# Stacking Bond 排程算法 — 流程与函数说明

> 对应设计文档《GTX FSO项目设计说明书-Litho-V0.1》Stacking Bond 章节（RFP 2.1.5）。
> 本文说明整个算法的执行流程、每个阶段调用了哪些函数、以及代码与数学模型的对应关系。

## 目录
1. [一句话概述](#一句话概述)
2. [整体流程图](#整体流程图)
3. [各阶段详解与函数清单](#各阶段详解与函数清单)
4. [数学模型与代码对应表](#数学模型与代码对应表)
5. [关键业务规则](#关键业务规则)
6. [配置项](#配置项)
7. [与 Litho 主排程的接入](#与-litho-主排程的接入)

---

## 一句话概述

把每个 Lot 的 **Stacking Bond Group**（多层需同机台连续加工的工艺段）在首个绑定站点分配给候选机台，使各机台未来 T 天（T = max(30, max CT)，不设上限）的负载均衡（Load Balance）；结果行（不落中间表）在解解释阶段直接按两张 UI 展示表行形状生成，按 `stacking.bond.result.mode` 开关二选一落库到 `UI_STACKING_BOND_DAY_LOAD` / `UI_STACKING_BOND_BIND_DETAIL`（direct=算法内直接落库 / message=发消息由 fso-job 监听落库，落库统一在 `StackingBondUiTableWriter` 仅补列），其中状态为"decision"的行作为 runpath constraint 接入 Litho 主排程。

---

## 整体流程图

```
AlgorithmTaskExecutor（定时任务 / 手动触发，按 @Model("stackingBond") 自动分流）
        │
        ▼
┌─ 阶段0 模型入口 ────────────────────────────────────────────────┐
│ StackingBondModel.run(TaskInfo)                                  │
│   ① MDC / DataManager 会话初始化（照 LithoSchedulingModel 模板）   │
│   ② input = preprocessor.build(taskInfo, dm)   ← 前处理           │
│   ③ schedulingTime 兜底（日期锚点，不入库）                        │
│   ④ objectLoader = StackingBondScheduler.mainScheduler(input)     │
│   ⑤ 校验 input.status == SUCCESS，失败 → Abnormal                 │
│   ⑥ 结果行按 stacking.bond.result.mode 开关：                      │
│      direct → uiTableWriter.write(同事务写 UI 两表)               │
│      message(默认) → 发布结果消息(fso-job 监听落库)               │
└───────────────────────────────────────────────────────────────────┘
        │④
        ▼
┌─ 阶段1 入参装载 ────────────────────────────────────────────────┐
│ StackingBondScheduler.mainScheduler(input)                        │
│   StackingBondObjectLoader(input)  ← 构造函数内完成全部归一化      │
│     · normalizeHorizon()      推演周期兜底下限 30（不设上限）     │
│     · loadGroups()            逐 lot 遍历 group                   │
│        · 候选机台直接取前处理给定值（group.candidateEqps）          │
│        · 已绑 group 候选收缩为 [boundEqp]（不在候选则补入）          │
│        · 汇总 group 天片数（各 layer 按天取片数，跨天已由前处理分割） │
│     · loadFreeLayers()        逐 lot 遍历 free layer（同构）       │
│     · addCandidateEqps()      候选补入总机台集（保证 L_jt 稠密）    │
│     · toIntPcs()              片数防御性取整（floor）              │
└───────────────────────────────────────────────────────────────────┘
        │
        ▼
┌─ 阶段2 MIP 建模 + 三轮 Lexicographic 求解 ───────────────────────┐
│ StackingBondEngine.run()                                          │
│   createSolver()          MPSolver 创建：SCIP 优先，降级 CBC        │
│   setIndexer()            ModelIndex.buildIndex()（天数数组/上界）  │
│   （groups 与 freeLayers 均空 → 短路返回成功）                      │
│   setVariables()          ModelVariables.buildVariables()          │
│   setRules()              ModelRules 三条约束                      │
│   setObjectives()         实例化 ModelObjectives                   │
│   buildObjectiveAux()     min/max 线性化辅助约束                   │
│                                                                   │
│   Round1  O1 全线负载均衡:                                          │
│     objOverallBalance() → solveRound("round1")                    │
│     o1UpperBoundConstraint(o1*)  ← 固定 O1 最优上界                │
│   Round2  O2 峰值负载:                                             │
│     objPeakLoad() → solveRound("round2")                          │
│     o2UpperBoundConstraint(o2*)                                   │
│   Round3  O3 每日负载均衡:                                          │
│     objDailyBalance() → solveRound("round3")                      │
│   （第 2/3 轮失败 → 回退保留上一轮解，不中断）                        │
│   ModelSolutions.interpretSolutions()  ← 阶段3                    │
└───────────────────────────────────────────────────────────────────┘
        │
        ▼
┌─ 阶段3 解解释（X/Y 变量值 → UI 行形状结果 DTO）─────────────────────┐
│ ModelSolutions.interpretSolutions()                               │
│   interpretAssignments()    X/Y 求解值回写 assignedEqp             │
│   buildBondRows()           StackingBondDayLoadRow 行（=DAY_LOAD 行形状）│
│      每 (机台, 等值负载段) 一行：(机台,天) 跨 lot 聚合分项            │
│      → 相邻等值天合并；HAS_NEW_SEGMENT 标段首                        │
│      状态规则 groupStatusMap()：                                    │
│        已绑机台     → bound                                         │
│        最早未绑 group → decision（唯一接入 runpath 的来源）          │
│        其余未绑 group → pending（投影分配，仅用于负载展示）          │
│        free layer     → free                                       │
│   buildLoadRows()           StackingBondBindRow 行（=BIND_DETAIL │
│      行形状）每 (段, 机台) 一行：主机台/投影行 + 候选行              │
│   logSolutionStats()        求解统计日志（O1/O2/O3 实际值）          │
└───────────────────────────────────────────────────────────────────┘
```

---

## 各阶段详解与函数清单

### 阶段0：模型入口 `model/StackingBondModel.java`

| 函数 | 说明 |
|---|---|
| `run(TaskInfo)` | 唯一对外入口。implements `OrtoolsModel`，由 `AlgorithmTaskExecutor` 按 `@Model("stackingBond")` 注解自动分流调用，无需改 executor。taskInfo 为 null 时返回 `Abnormal` |
| （run 内部）`preprocessor.build(taskInfo, dm)` | 调用前处理构建入参（见 `StackingBondPreprocessorImpl`，5 步实现） |
| （run 内部）结果落库 | 按 `stacking.bond.result.mode` 开关：direct → `uiTableWriter.write(message)`（同事务写 UI 两表）；message（默认）→ `messageBuffer.publishMessage(message, errorHandler)` 由 fso-job 监听落库（见阶段4） |
| （run 内部）MDC / `DataManager` 初始化与清理 | 与 `LithoSchedulingModel.run` 完全一致的会话管理模板 |

### 阶段1：入参装载 `port/StackingBondObjectLoader.java` + `application/StackingBondScheduler.java`

| 类.函数 | 说明 |
|---|---|
| `StackingBondScheduler.mainScheduler(input)` | 静态入口：new ObjectLoader → new Engine → engine.run()；求解失败将 `input.status` 置 `FAILED`，返回装载器（含结果行容器） |
| `StackingBondObjectLoader(...)`（构造） | 全部归一化在此完成 |
| `normalizeHorizon(int)` | 推演周期兜底：<30 兜底 30，不设上限（T = max(30, max CT)） |
| `loadGroups(lot)` | 逐 group：前处理给定候选 → 已绑收缩/补入 → 天片数汇总（lot 不同 layer 不会同天加工，直接按天取片数、同天冲突告警）；候选空或无正片数天则剔除并告警 |
| `loadFreeLayers(lot)` | free layer 同构处理 |
| （已移除） | group 候选机台由前处理给定（`StackingBondGroupInput.candidateEqps`），不再从各层候选取交集 |
| `addCandidateEqps(candidates)` | 候选补入总机台集 eqpIds，保证负载目标按全部机台计算 |
| `toIntPcs(double)` | 片数取整（前处理已保证按占用比例累计取整、余数归末日的整数拆分，此处兜底） |

> **入参对象（`port/StackingBondInputData` 等 6 个类）**：`dayWaferCounts`（day→片数）就是前处理 Step 1 时间分组的**完整产物**（含跨天分割），`dayReticleId`（day→该天所用 reticle）与片数同步落天；算法引擎**零时间推演逻辑**。前处理职责（可绑机台判定、CT 计算、时间分组）见 `StackingBondPreprocessor` 接口 Javadoc，实现见 `StackingBondPreprocessorImpl`。

### 阶段2：建模与求解 `engine/StackingBondEngine.java` + `engine/mip/` 四件套

**引擎主管线**

| 函数 | 说明 |
|---|---|
| `run()` | 主管线：建求解器 → 四件套 → 三轮 lexicographic 求解 → 解解释 |
| `createSolver()` | `MPSolver.createSolver(STACKING_BOND_SOLVER)`，SCIP 不可用降级 CBC，均不可用置 FAILED |
| `setIndexer()` / `setVariables()` / `setRules()` / `setObjectives()` | 四件套实例化（照 Litho CpModelBase 管线结构，但基于 MPSolver 自建） |
| `solveRound(roundName)` | 单轮求解：`setTimeLimit(min(单轮上限20s, 总预算60s剩余))` → `solver.solve()`；`OPTIMAL/FEASIBLE` 判成功并快照变量值，`INFEASIBLE/UNKNOWN` 返回失败 |
| `snapshotSolution()` | 快照最近成功解的变量值（失败轮不清空，保证解释始终用有效解） |
| `remainingBudgetSeconds()` | 总预算 `STACKING_BOND_TOTAL_TIME_LIMITS` 的剩余秒数 |

**ModelIndex.buildIndex()**：机台集/group/freeLayer 列表、天数数组 `days[0..T-1]`、负载上界 `maxLoadBound = 总片数+1`。

**ModelVariables.buildVariables()**（全部变量）：

| 函数 | 变量 | 键 | 说明 |
|---|---|---|---|
| `buildXVars()` | X_ikj（Bool） | `lotId,groupId,eqpId` | 未绑 group × 候选机台；**已绑 group 唯一候选直接加约束固定 X=1**（=设计文档约束4） |
| `buildYVars()` | Y_ilj（Bool） | `lotId,layerId,eqpId` | free layer × 候选机台 |
| `buildLVars()` | L_ijt（Int[0,上界]） | `lotId,eqpId,t` | **稀疏**：仅系数>0 的 (i,j,t) |
| `buildLJtVars()` | L_jt（Int） | `eqpId,t` | **稠密**：全机台×全天（空闲机台 0 负载计入 min/max） |
| `buildAuxVars()` | o1Max/o1Min/peak/dayMax[t]/dayMin[t] | — | 目标线性化辅助变量 |

**ModelRules**（约束，MPSolver 无 addExactlyOne/addImplication，用 MPConstraint 表达）：

| 函数 | 数学表达 | 实现 |
|---|---|---|
| `oneGroupExactlyOneEqp()` | Σ_j X_ikj = 1 | `makeConstraint(1,1)` + 各候选 `setCoefficient(x,1)` |
| `oneFreeLayerExactlyOneEqp()` | Σ_j Y_ilj = 1 | 同上对 Y |
| `loadDefinition()` | L_ijt = Σ WaferCount·X + Σ WaferCount·Y；L_jt = Σ_i L_ijt | `makeConstraint(0,0)` 等式；无贡献的 (j,t) 固定 L_jt=0 防变量游离 |

**ModelObjectives**（三轮目标 + 上界约束）：

| 函数 | 目标表达式 | 说明 |
|---|---|---|
| `buildObjectiveAux()` | o1Max ≥ Σ_t L_jt ∀j；o1Min ≤ Σ_t L_jt ∀j；peak ≥ L_jt；dayMax[t] ≥ L_jt；dayMin[t] ≤ L_jt | min/max 线性化，一次建好 |
| `objOverallBalance()` | **O1** = min (o1Max − o1Min) | `objective().clear()` 后重设系数（MPSolver 目标可反复修改） |
| `objPeakLoad()` | **O2** = min peak | |
| `objDailyBalance()` | **O3** = min Σ_t (dayMax[t] − dayMin[t]) | |
| `o1UpperBoundConstraint(ub)` | (o1Max−o1Min) ≤ o1\* | Round1 最优值固定，实现 lexicographic |
| `o2UpperBoundConstraint(ub)` | peak ≤ o2\* | Round2 最优值固定 |

### 阶段3：解解释 `engine/ModelSolutions.java`

| 函数 | 说明 |
|---|---|
| `interpretSolutions()` | 总入口：赋值回写 → 主表行 → 负载行 → 统计日志 |
| `interpretAssignments()` | 遍历 xVars/yVars，`solutionValue() > 0.5` 判 1，回写 `assignedEqpByGroup/assignedEqpByFreeLayer` |
| `groupStatusMap()` | 状态规则（见下图） |
| `buildBondRows()` | 每 (机台, 等值负载段) 一行（=UI_STACKING_BOND_DAY_LOAD 行形状）：(机台,天) 跨 lot 聚合分项负载 → 相邻等值天合并，HAS_NEW_SEGMENT 标段首 |
| `buildLoadRows()` | 每 (段, 机台) 一行（=UI_STACKING_BOND_BIND_DETAIL 行形状）：主机台/投影机台行（承载段负载）+ 其余候选机台行；startTime/endTime=段起止加工时间；status 存英文码 |
| `anchorDate()` | 日期锚点 = 入参 schedulingTime（缺省当前时间）所在日零点 |
| `logSolutionStats()` | 从稠密 L_jt 解值反算 O1/O2/O3 实际值并打日志 |

### 阶段4：结果落库 `application/StackingBondUiTableWriter.java`

`RESULT_STACKING_BOND` / `RESULT_STACKING_BOND_LOAD` 两张算法结果中间表已取消；结果行在阶段3 由 ModelSolutions 直接按两张 UI 展示表行形状生成，**落库侧不再做转换**。

| 函数 | 说明 |
|---|---|
| `write(message)` | `@Transactional(rollbackFor=Exception.class)`；仅补列（SCHEDULING_TIME、STAGE/STEP 由消息 lot 元数据补全、审计字段）后按 SCHEDULING_TIME 先删后插落库；空列表 guard |
| 调用方式一（direct） | `stacking.bond.result.mode=direct`：算法模型内直接调用（算法模块可依赖 fso-commons mapper） |
| 调用方式二（message，默认） | 算法发布结果消息，fso-job `MergeStackingBondUiListener` 仅委托 `uiTableWriter.write(message)` |

---

## 数学模型与代码对应表

| 设计文档符号 | 含义 | 代码位置 |
|---|---|---|
| i, k, l, m, j, t | Lot / group / free layer / group 内 layer / Eqp / Day | `StackingBondGroupKey`、`StackingBondFreeLayerKey`、layer 入参、`eqpIds`、`days[]` |
| T = max(30, max CT) | 推演周期 | `StackingBondInputData.horizonDays`（前处理算，T = max(30, max CT) 不设上限）→ `ObjectLoader.normalizeHorizon` 兜底下限 |
| CycleTime_ikm / StackRemain / FreeCT / FreeRemain | CT 与剩余 CT | `StackingBondLayerInput.cycleTimeMinutes/remainCtMinutes`、`FreeLayerInput` 同构 |
| WaferCount_ikmt（跨天分割） | 各天片数 | `dayWaferCounts`（前处理产物）→ `ObjectLoader.groupDayWafer/freeLayerDayWafer` |
| X_ikj | group 分配机台 | `ModelVariables.buildXVars()`，键 `lotId,groupId,eqpId` |
| Y_ilj | free layer 分配机台 | `ModelVariables.buildYVars()` |
| L_ijt / L_jt | lot 日负载 / 机台日负载 | `buildLVars()`（稀疏）/ `buildLJtVars()`（稠密）；等式在 `ModelRules.loadDefinition()` |
| 约束① ΣX=1 / ② ΣY=1 | 唯一性 | `ModelRules.oneGroupExactlyOneEqp()` / `oneFreeLayerExactlyOneEqp()` |
| 约束④ 已绑 X_ikj0=1 | 已绑固定 | `ModelVariables.buildXVars()` 内对 bound group `makeConstraint(1,1)` |
| O1 / O2 / O3 | 全线 / 峰值 / 每日负载均衡 | `ModelObjectives.objOverallBalance/objPeakLoad/objDailyBalance`；分层求解在 `StackingBondEngine.run()` 三轮 |
| 出参（最早决策 group 接入 runpath） | 本次决策行 | `ModelSolutions.groupStatusMap()` + `UI_STACKING_BOND_BIND_DETAIL.STATUS='decision' AND IS_PRIMARY=1` |

---

## 关键业务规则

1. **可绑机台**（前处理职责，接口已定义）：首层查 `LITHO_RETICLE_FIRST_LAYER_USER_CONFIG` ∩ RUNPATH；非首层查 `LOT_VERTICAL_CONTROL`（**匹配不到绑定机台 → 该 layer 按 free layer 输出**，仍走 group 内 free layer 的 PRE_TOOL 规则，不再并入 group 段）；free layer 分 PS/SN 两条规则；group 内 free layer 按 PRE_TOOL + PARA_ENABLE 查 `LITHO_PE_SETUP_RUNPATH_CONFIG`。
2. **跨天分割**：CT 跨天时按各天占用比例**累计向下取整、余数归末日**（整数片数且总和不变，引擎不做缩放）。
3. **机台全集派生**：eqpIds = 所有 group 与 free layer 可选机台的并集（不由入参指定）；L_jt 按该全集稠密构建，无负载机台以 0 参与 max/min。
4. **每 lot 至多一个"本次决策"**：按输入顺序（工艺顺序）第一个未绑 group；全已绑则无该状态行。
5. **lexicographic 容错**：第 2/3 轮理论上不可能不可行（上界为前轮 incumbent 实现值），若发生则回退保留上一轮解继续落库。
6. **求解超时**：FEASIBLE（超时未证最优）轮仍用 incumbent 值作上界，后续轮必可行。

## 配置项（环境变量，`common/StackingBondConfig.java`）

| 环境变量 | 默认 | 说明 |
|---|---|---|
| `STACKING_BOND_SOLVER` | SCIP | MIP 后端（备选 CBC） |
| `STACKING_BOND_TIME_LIMITS` | 20 | 单轮求解上限（秒） |
| `STACKING_BOND_TOTAL_TIME_LIMITS` | 60 | 三轮总预算（秒） |
| （无上限配置项） | — | 推演周期 T = max(30, max CT)：只有下限 30（`STACKING_BOND_MIN_HORIZON` 常量），不设上限 |

Spring 配置（`fso-starter` application-*.yml）：`stacking.bond.result.mode` = `direct`（算法内直接写 UI 两表）/ `message`（默认，发消息由 fso-job 监听写库）。

## 与 Litho 主排程的接入

- 接入点：`fso-model/.../data/litho/runpath/RunPathData.getData()`（现为空壳）。
- 契约：前处理实现时查询 `UI_STACKING_BOND_BIND_DETAIL` 中 `STATUS='decision' AND IS_PRIMARY=1 AND IS_DELETE=0 AND MODEL_VERSION=当前版本` 的行，映射为 runpath 机台候选约束喂给 Litho 排程。
- 本算法模块不改动 RunPathData，仅登记该契约（见 `StackingBondPreprocessor` Javadoc）。

## 测试

当前仓库暂无 stackingbond 单测（依赖内网私有仓库无法离线 `mvn` 构建），本地以 IDE 静态诊断 + 内网构建验证。

### 测试接口（`fso-web` `TestController`）

| 接口 | 说明 |
|---|---|
| `POST /fso/test/stackingBond` | 仅跑前处理，返回 `StackingBondInputData` |
| `POST /fso/test/stackingBond/full` | 前处理 + MIP 求解，返回 `bondRows` / `loadRows`（不写 UI 两表） |
| `POST /fso/test/setRunPath` | 设置进程内 runpath 缓存（body 为 `List<RunPathData>`） |

公共参数：`capability`（默认 `Y-RSM-FE`）、`model`（默认 `stackingBond`）、`scene`（默认 `default`）。

- `/fso/test/stackingBond` 额外支持 `lotId`，传了只返回该 lot 的前处理结果。
- `/fso/test/stackingBond/full` 额外支持 `includeInput=true`，响应中附带前处理入参。
- runpath 可先调 `/fso/test/setRunPath` 设置，也可直接在请求 body 传 `List<RunPathData>`；为空时 20 步内的 layer 取不到机台会被跳过。

示例：

```bash
curl -X POST 'http://localhost:8080/fso/test/stackingBond/full?capability=Y-RSM-FE&includeInput=true' \
  -H 'Content-Type: application/json' \
  -d '[{"product":"P1","productVersion":"V1","plan":"PLAN1","planVersion":"V1","stepId":"S1","stepSeq":"10","eqpId":"E1","capability":"Y-RSM-FE"}]'
```

响应字段：`status`、`modelVersion`、`schedulingTime`、`horizonDays`、`bondRows`、`loadRows`，`includeInput=true` 时额外含 `input`。
