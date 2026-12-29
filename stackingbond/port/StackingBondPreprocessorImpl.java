package com.pxsemi.fso.algorithm.scheduling.stackingbond.port;

import cn.hutool.core.collection.CollectionUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pxsemi.fso.algorithm.scheduling.stackingbond.common.StackingBondConfig;
import com.pxsemi.fso.common.domain.FsoLotVerticalControl;
import com.pxsemi.fso.common.domain.FsoStackingLayerGroup;
import com.pxsemi.fso.common.domain.LithoPeSetupRunpathConfig;
import com.pxsemi.fso.common.domain.LithoReticleFirstLayerUserConfig;
import com.pxsemi.fso.common.domain.ProductFlowSource;
import com.pxsemi.fso.common.domain.SourceEqpInfo;
import com.pxsemi.fso.common.source.mapper.FsoLotVerticalControlMapper;
import com.pxsemi.fso.common.source.mapper.FsoStackingLayerGroupMapper;
import com.pxsemi.fso.common.source.mapper.LithoPeSetupRunpathConfigMapper;
import com.pxsemi.fso.common.source.mapper.LithoReticleFirstLayerUserConfigMapper;
import com.pxsemi.fso.common.source.mapper.ProductFlowSourceMapper;
import com.pxsemi.fso.common.source.mapper.SourceEqpInfoMapper;
import com.pxsemi.fso.common.util.StringUtil;
import com.pxsemi.fso.model.Constants.Constants;
import com.pxsemi.fso.model.data.DataManager;
import com.pxsemi.fso.model.data.litho.constants.ScannerConstants;
import com.pxsemi.fso.model.data.litho.domain.Step;
import com.pxsemi.fso.model.data.litho.handler.LithoLotData;
import com.pxsemi.fso.model.data.litho.handler.LocalCacheRepository;
import com.pxsemi.fso.model.data.litho.runpath.RunPathData;
import com.pxsemi.fso.model.mapper.LithoSchedulingMapper;
import com.pxsemi.fso.solver.model.data.TaskInfo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;


@Slf4j
@Component
public class StackingBondPreprocessorImpl implements StackingBondPreprocessor {
    /** 分钟/天 */
    private static final double MINUTES_PER_DAY = 1440.0;
    /** RUNPATH 过滤机台的步数范围（设计文档：站点距离 20 步以内才通过 runpath 过滤） */
    private static final int RUNPATH_STEP_RANGE = 20;
    /** 最大process step限制，待改为配置，和主排程MAXSTEP对齐 */
    private static final int MAX_STEP_LIMIT = 500;
    private static final DateTimeFormatter VERSION_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final ProductFlowSourceMapper productFlowSourceMapper;
    private final FsoStackingLayerGroupMapper stackingLayerGroupMapper;
    private final FsoLotVerticalControlMapper lotVerticalControlMapper;
    private final LithoReticleFirstLayerUserConfigMapper firstLayerConfigMapper;
    private final LithoPeSetupRunpathConfigMapper peSetupRunpathConfigMapper;
    private final SourceEqpInfoMapper sourceEqpInfoMapper;
    private final LocalCacheRepository localCacheRepository;
    private final LithoSchedulingMapper lithoSchedulingMapper;

    public StackingBondPreprocessorImpl(ProductFlowSourceMapper productFlowSourceMapper,
                                        FsoStackingLayerGroupMapper stackingLayerGroupMapper,
                                        FsoLotVerticalControlMapper lotVerticalControlMapper,
                                        LithoReticleFirstLayerUserConfigMapper firstLayerConfigMapper,
                                        LithoPeSetupRunpathConfigMapper peSetupRunpathConfigMapper,
                                        SourceEqpInfoMapper sourceEqpInfoMapper,
                                        LocalCacheRepository localCacheRepository,
                                        LithoSchedulingMapper lithoSchedulingMapper) {
        this.productFlowSourceMapper = productFlowSourceMapper;
        this.stackingLayerGroupMapper = stackingLayerGroupMapper;
        this.lotVerticalControlMapper = lotVerticalControlMapper;
        this.firstLayerConfigMapper = firstLayerConfigMapper;
        this.peSetupRunpathConfigMapper = peSetupRunpathConfigMapper;
        this.sourceEqpInfoMapper = sourceEqpInfoMapper;
        this.localCacheRepository = localCacheRepository;
        this.lithoSchedulingMapper = lithoSchedulingMapper;
    }

    @Override
    public StackingBondInputData build(TaskInfo taskInfo, DataManager dm) {
        LocalDateTime schedulingTime = Constants.SCHEDULE_TIME;
        String modelVersion = buildModelVersion(taskInfo, schedulingTime);
        List<LithoLotData> lotDataList = dm == null ? null : dm.getList(LithoLotData.class);
        if (lotDataList == null || lotDataList.isEmpty()) {
            log.warn("stacking bond 前处理：会话内无待排 lot，model:{}", taskInfo == null ? null : taskInfo.getModel());
            return StackingBondInputData.builder()
                    .modelVersion(modelVersion)
                    .schedulingTime(schedulingTime)
                    .horizonDays(StackingBondConfig.STACKING_BOND_MIN_HORIZON)
                    .lots(Collections.emptyList())
                    .status(StackingBondInputData.STATUS_SUCCESS)
                    .build();
        }
        // 配置数据一次装载（表量级小，整表读取后内存匹配）
        List<FsoStackingLayerGroup> layerGroups = selectActive(stackingLayerGroupMapper,
                FsoStackingLayerGroup::getIsDelete, FsoStackingLayerGroup::getLayer);
        List<FsoLotVerticalControl> verticalControls = selectActive(lotVerticalControlMapper,
                FsoLotVerticalControl::getIsDelete, FsoLotVerticalControl::getLotId);
        List<LithoReticleFirstLayerUserConfig> firstLayerConfigs = selectActive(firstLayerConfigMapper,
                LithoReticleFirstLayerUserConfig::getIsDelete, LithoReticleFirstLayerUserConfig::getLayer);
        List<LithoPeSetupRunpathConfig> peRunpathConfigs = selectActive(peSetupRunpathConfigMapper,
                LithoPeSetupRunpathConfig::getIsDelete, LithoPeSetupRunpathConfig::getProdId);

        // 机台能力组：capability → 机台列表（该 layer 的"机组"）
        Map<String, List<String>> eqpsByCapability = loadEqpsByCapability();
        // lot 当前 layer 已绑机台：key = lotId + "|" + layer
        Map<String, String> boundEqpMap = verticalControls.stream()
                .filter(v -> notBlank(v.getLotId()) && notBlank(v.getLayer()))
                .collect(Collectors.toMap(
                        v -> v.getLotId() + "|" + v.getLayer().trim(),
                        FsoLotVerticalControl::getEquipId,
                        (a, b) -> notBlank(b) ? b : a));

        List<StackingBondLotInput> lots = new ArrayList<>();
        int maxDecisionCycleTimeDays = 0;
        for (LithoLotData lotData : lotDataList) {
            if (lotData == null || isBlank(lotData.getLotId())) {
                continue;
            }
            LotBuildResult result = buildLot(lotData, layerGroups, firstLayerConfigs,
                    peRunpathConfigs, boundEqpMap, eqpsByCapability);
            if (result != null) {
                lots.add(result.lotInput);
                maxDecisionCycleTimeDays = Math.max(maxDecisionCycleTimeDays, result.decisionCycleTimeDays);
            }
        }
        // 推演周期 T = max(30, max_i StackingBondCycleTime_i)
        // StackingBondCycleTime_i = lot 到需要决策 stacking bond 的最后一层 layer 的 CT
        int horizonDays = Math.max(StackingBondConfig.STACKING_BOND_MIN_HORIZON, maxDecisionCycleTimeDays);
        log.info("stacking bond 前处理完成: modelVersion={}, horizonDays={}, lots={}, groups={}, freeLayers={}",
                modelVersion, horizonDays, lots.size(),
                lots.stream().mapToInt(l -> l.getGroups() == null ? 0 : l.getGroups().size()).sum(),
                lots.stream().mapToInt(l -> l.getFreeLayers() == null ? 0 : l.getFreeLayers().size()).sum());
        return StackingBondInputData.builder()
                .modelVersion(modelVersion)
                .schedulingTime(schedulingTime)
                .horizonDays(horizonDays)
                .lots(lots)
                .status(StackingBondInputData.STATUS_SUCCESS)
                .build();
    }

    // ==================== 单 lot 构建 ====================
    /** 单 lot 构建结果：decisionCycleTimeDays = 该 lot 到最后一个待决策 layer 的 CT 累计（天，无待决策 group 时为 0） */
    private record LotBuildResult(StackingBondLotInput lotInput, int decisionCycleTimeDays) {
    }

    /**
     * 构建单 lot 入参：遍历剩余 flow，逐 scanner layer 分组（group/free layer）、
     * 判定可绑机台、计算 CT、按光标做时间分组。
     * 改造：使用resolveFullRemainingFlow获取经过rework解析完整后续flow，不会截断于第一个scanner
     */
    private LotBuildResult buildLot(LithoLotData lotData,
                                    List<FsoStackingLayerGroup> layerGroups,
                                    List<LithoReticleFirstLayerUserConfig> firstLayerConfigs,
                                    List<LithoPeSetupRunpathConfig> peRunpathConfigs,
                                    Map<String, String> boundEqpMap,
                                    Map<String, List<String>> eqpsByCapability) {
        String lotId = lotData.getLotId();
        String product = lotData.getProduct();

        // 1、查询原始工艺模板flow
        List<ProductFlowSource> originTemplateFlow;
        try {
            LambdaQueryWrapper<ProductFlowSource> wrapper = new LambdaQueryWrapper<ProductFlowSource>()
                    .eq(ProductFlowSource::getProduct, lotData.getProduct())
                    .eq(ProductFlowSource::getProductVersion, lotData.getProductVersion())
                    .eq(ProductFlowSource::getPlan, lotData.getPlan())
                    .eq(ProductFlowSource::getPlanVersion, lotData.getPlanVersion())
                    .orderByAsc(ProductFlowSource::getStepIndex);
            originTemplateFlow = productFlowSourceMapper.selectList(wrapper);
        } catch (Exception e) {
            log.error("stacking bond 前处理：查询原始product flow模板失败, lot:{}", lotId, e);
            return null;
        }
        if (CollectionUtil.isEmpty(originTemplateFlow)) {
            log.warn("stacking bond 前处理：lot原始flow模板为空，跳过, lot:{}", lotId);
            return null;
        }

        Integer currentStepAbsSeq = lotData.getStepAbsSeq();
        if (currentStepAbsSeq == null) {
            log.warn("stacking bond 前处理：lot stepAbsSeq为空，跳过, lot:{}", lotId);
            return null;
        }

        // 2、复刻rework解析逻辑，拿到完整后续flow，不会在第一个scanner截断
        List<ProductFlowSource> flow = resolveFullRemainingFlow(originTemplateFlow,
                currentStepAbsSeq,
                lotData.getStepType(),
                lotData.getMappingStepSeq(),
                MAX_STEP_LIMIT);

        if (CollectionUtil.isEmpty(flow)) {
            log.warn("stacking bond 前处理：lot解析后剩余flow为空，跳过, lot:{}", lotId);
            return null;
        }

        // lot 的 runpath 明细（LocalCacheRepository 全量缓存，按 product/plan/version 过滤）
        List<RunPathData> lotRunPath = loadLotRunPath(lotData);
        Map<Integer, Integer> stepOrdinal = buildStepOrdinal(originTemplateFlow);
        int currentOrdinal = stepOrdinal.getOrDefault(currentStepAbsSeq, 0);
        GroupBuilderBag bag = new GroupBuilderBag();
        // group → 该 group 最后一层的光标天数（含该层 CT），用于 horizon 取值
        Map<String, Double> groupLastLayerCursor = new LinkedHashMap<>();
        List<StackingBondFreeLayerInput> freeLayers = new ArrayList<>();
        // 同 layer 合并：layer → 已构建的 free layer 记录（一个 layer 一条）
        Map<String, StackingBondFreeLayerInput> freeLayerByLayer = new LinkedHashMap<>();
        // 紧邻上一层 layer 的绑定机台（PRE_TOOL，单值；上一层未绑定或中断则为 null）
        String prevBoundEqp = null;
        double cursor = 0.0;

        for (ProductFlowSource step : flow) {
            String layer = trimToNull(step.getLayerId());
            boolean scannerStep = isScannerCapability(step.getCapability());
            double ctMinutes = resolveCtMinutes(step);
            double ctDays = ctMinutes / MINUTES_PER_DAY;
            // 设计文档 Step 1.2：lot 当前层按剩余 CT（StackRemain）参与推演，其余层按整层 CT
            Double remainCt = step.getStepIndex() != null && step.getStepIndex().equals(currentStepAbsSeq)
                    ? ctMinutes : null;
            double occupiedDays = (remainCt != null ? remainCt : ctMinutes) / MINUTES_PER_DAY;
            int distance = resolveStepDistance(stepOrdinal, currentOrdinal, currentStepAbsSeq, step.getStepIndex());

            // 非 scanner step / 无 layer：仅推进光标（层间间隔），不参与分组
            if (!scannerStep || layer == null) {
                cursor += Math.ceil(ctDays);
                continue;
            }

            // ===== 第一步：layer → stacking bond group 匹配 =====
            FsoStackingLayerGroup matched = matchStackingGroup(layerGroups, product, layer,
                    lotData.getTech(), step.getCapability());

            // ===== 第二步：查询 layer 对应的可绑机台 =====
            String boundEqp = boundEqpMap.get(lotId + "|" + layer);
            boolean isFirstLayer = false;
            if (matched != null) {
                if (isBlank(matched.getLayrUsc())) {
                    log.error("stacking bond 前处理冲突：layer 已匹配 stacking group 但 LAYR_USC 为空，无法判定组内首层, lot:{}, layer:{}, group:{}",
                            lotId, layer, matched.getStackingGroup());
                } else {
                    isFirstLayer = isFirstLayerInGroup(matched, layerGroups);
                    if (isFirstLayer && hasAmbiguousFirstLayerOrder(matched, layerGroups)) {
                        log.error("stacking bond 前处理冲突：stacking group 内存在多个最小 LAYR_USC，首层判定不唯一, lot:{}, layer:{}, group:{}, layrUsc:{}",
                                lotId, layer, matched.getStackingGroup(), trimToNull(matched.getLayrUsc()));
                    }
                    if (isFirstLayer && notBlank(boundEqp)) {
                        log.error("stacking bond 前处理冲突：layer 同时命中首层(LAYR_USC)与 LOT_VERTICAL_CONTROL 垂直绑定, lot:{}, layer:{}, group:{}, boundEqp:{}",
                                lotId, layer, matched.getStackingGroup(), boundEqp);
                    }
                }
            }

            // 设计文档 6.2.3：非首层 layer 在 LOT_VERTICAL_CONTROL 中匹配不到绑定机台 → 该 layer 按
            // free layer 处理（仍属“group 内的 free layer”，PRE_TOOL 规则照常生效），不并入 group 段；
            // LAYR_USC 为空属数据异常，保守保持归组、不做改判
            boolean groupFreeLayer = matched != null && !isFirstLayer && isBlank(boundEqp)
                    && notBlank(matched.getLayrUsc());
            boolean groupMember = matched != null && !groupFreeLayer;
            if (groupFreeLayer) {
                log.info("stacking bond 前处理：group 内非首层未命中 LOT_VERTICAL_CONTROL，改判为 free layer, lot:{}, layer:{}, group:{}",
                        lotId, layer, matched.getStackingGroup());
            }

            List<String> candidates;
            if (isFirstLayer) {
                // 首层 layer
                candidates = firstLayerCandidates(lotData, layer,
                        stationEqps(step, lotData, lotRunPath, eqpsByCapability, distance),
                        firstLayerConfigs);
            } else if (notBlank(boundEqp)) {
                // 非首层，LOT_VERTICAL_CONTROL命中
                candidates = List.of(boundEqp);
            } else {
                // group 内 free layer：PRE_TOOL = 紧邻上一层的绑定机台（单值）
                String preTool = matched != null ? prevBoundEqp : null;
                candidates = freeLayerCandidates(matched != null, step, product, step.getStage(), preTool,
                        peRunpathConfigs, lotData, lotRunPath, eqpsByCapability, distance);
            }

            if (candidates.isEmpty()) {
                // 业务口径：无可绑机台属异常，打 ERROR 后跳过（该层不贡献负载）
                log.error("stacking bond 前处理：layer 无可绑机台，跳过该 layer（不贡献负载）, lot:{}, layer:{}, step:{}, group:{}",
                        lotId, layer, step.getStepSeq(), matched == null ? null : matched.getStackingGroup());
                prevBoundEqp = null;
                cursor = advanceCursor(cursor, occupiedDays);
                continue;
            }

            // ===== 时间分组（设计文档算法建模 Step 1：光标推进 + 跨天按比例分割片数） =====
            Map<Integer, Double> dayWaferCounts = splitWaferByDay(lotData.getWaferCount(), cursor, occupiedDays);
            // 光标推演到哪天就把该 step 的 reticle 记到哪天
            Map<Integer, String> dayReticleId = fillDayReticle(trimToNull(step.getReticleId()),
                    dayWaferCounts.keySet());

            // ===== 组装：group 成员归并 group 段 / free layer 独立段（同 layer 合并为一条） =====
            if (!groupMember) {
                // free layer：未匹配 group，或 group 内非首层未命中垂直绑定被改判；
                // 改判层仍匹配到 group，按“能匹配到的就填”填 LAYR_USC / STACKING_GROUP
                StackingBondFreeLayerInput exist = freeLayerByLayer.get(layer);
                if (exist == null) {
                    StackingBondFreeLayerInput freeLayer = StackingBondFreeLayerInput.builder()
                            .layerId(layer)
                            .layerAbsSeq(matched == null ? null : toLayerAbsSeq(matched.getLayrUsc()))
                            .stackBondGroupId(matched == null ? null : matched.getStackingGroup())
                            .candidateEqps(new ArrayList<>(candidates))
                            .cycleTimeMinutes(ctMinutes)
                            .remainCtMinutes(remainCt)
                            .dayWaferCounts(dayWaferCounts)
                            .dayReticleId(dayReticleId)
                            .build();
                    freeLayerByLayer.put(layer, freeLayer);
                    freeLayers.add(freeLayer);
                } else {
                    // 同 layer 再次出现：候选取交集 + 同天片数累加
                    mergeFreeLayer(lotId, exist, layer, candidates, ctMinutes, remainCt, dayWaferCounts, dayReticleId);
                    fillFreeLayerGroupInfo(exist, matched);
                }
                // free layer 不产生绑定机台，PRE_TOOL 中断
                prevBoundEqp = null;
            } else {
                bag.append(matched, layer, candidates, boundEqp, ctMinutes, remainCt, dayWaferCounts, dayReticleId);
                prevBoundEqp = notBlank(boundEqp) ? boundEqp.trim() : null;
            }
            cursor = advanceCursor(cursor, occupiedDays);
            if (groupMember) {
                // 记录该 group 最后一层的光标（含该层 CT）：horizon 取到最后一个待决策 layer 的 CT
                groupLastLayerCursor.put(matched.getStackingGroup(), cursor);
            }
        }

        if (bag.isEmpty() && freeLayers.isEmpty()) {
            log.warn("stacking bond 前处理：lot 无 stacking group / free layer，跳过, lot:{}", lotId);
            return null;
        }
        List<StackingBondGroupInput> groups = bag.buildGroups();
        StackingBondLotInput lotInput = StackingBondLotInput.builder()
                .lotId(lotId)
                .product(product)
                .flow(lotData.getPlan())
                .groups(groups)
                .freeLayers(freeLayers)
                .build();
        return new LotBuildResult(lotInput, lastDecisionCycleTimeDays(groups, groupLastLayerCursor));
    }


    /**
     * 复制 LithoLotData#findSuitableFlows rework解析逻辑，模式：获取完整后续flow，**不会在第一个scanner截断**
     * @param originTemplateFlow 该product/plan完整原始模板flow(已按stepIndex升序)
     * @param currentStepAbsSeq lot当前绝对stepIndex
     * @param stepType lot stepType rwk/rwk_return等
     * @param mappingStepSeq rework回跳stepSeq
     * @param maxStep 配置最大process step步数限制
     * @return 经过rework跳转解析，从当前站点往后全部ProductFlowSource，按stepIndex升序
     */
    private List<ProductFlowSource> resolveFullRemainingFlow(List<ProductFlowSource> originTemplateFlow,
                                                             Integer currentStepAbsSeq,
                                                             String stepType,
                                                             String mappingStepSeq,
                                                             int maxStep) {
        if (CollectionUtil.isEmpty(originTemplateFlow)) {
            return Collections.emptyList();
        }
        List<ProductFlowSource> flowSort = new ArrayList<>(originTemplateFlow);

        boolean isReworkLot = ScannerConstants.LOT_TYPE_REWORK.equalsIgnoreCase(stepType)
                || ScannerConstants.LOT_TYPE_REWORK_RETURN.equalsIgnoreCase(stepType);
        boolean scanReworkFlow = isReworkLot && !StringUtil.isBlank(mappingStepSeq);

        int startStepIndex = currentStepAbsSeq;
        int reworkEndIndex = -1;
        int processStep = 0;

        // ========== rework第一段扫描（不break scanner！！！） ==========
        if (scanReworkFlow) {
            for (ProductFlowSource fs : flowSort) {
                if (fs.getStepIndex() == null || fs.getStepIndex() < currentStepAbsSeq) {
                    continue;
                }
                if (isProcessStepType(fs.getStepType())) {
                    processStep++;
                    if (processStep > maxStep) {
                        log.warn("StackingBond resolveFullRemainingFlow rework第一段processStep > maxStep，lot截断，processStep={},maxStep={}", processStep, maxStep);
                        break;
                    }
                }
                String toStepSeq = fs.getToStepSeq();
                if (!StringUtil.isBlank(toStepSeq)) {
                    for (String toStep : toStepSeq.split(",")) {
                        if (mappingStepSeq.equals(toStep.trim())) {
                            reworkEndIndex = fs.getStepIndex();
                            break;
                        }
                    }
                }
                if (reworkEndIndex >= 0) {
                    break;
                }
            }

            // rework匹配到回跳点，解析第二段起点
            if (reworkEndIndex >= 0) {
                Integer mainFlowIndex = flowSort.stream()
                        .filter(fs -> mappingStepSeq.equals(fs.getStepSeq()))
                        .map(ProductFlowSource::getStepIndex)
                        .findFirst().orElse(null);
                if (mainFlowIndex != null) {
                    startStepIndex = mainFlowIndex;
                }
            }
        }

        // ========== 收集全部 >= startStepIndex 的step，不再遇到scanner就退出 ==========
        Set<Integer> collectedIdx = new LinkedHashSet<>();
        List<ProductFlowSource> result = new ArrayList<>();

        // rework第一段区间收集
        if (scanReworkFlow && reworkEndIndex > currentStepAbsSeq) {
            for (ProductFlowSource fs : flowSort) {
                if (fs.getStepIndex() == null) continue;
                if (fs.getStepIndex() >= currentStepAbsSeq && fs.getStepIndex() <= reworkEndIndex) {
                    if (collectedIdx.add(fs.getStepIndex())) {
                        result.add(fs);
                    }
                }
            }
        }
        // 主flow区间收集
        for (ProductFlowSource fs : flowSort) {
            if (fs.getStepIndex() == null) continue;
            if (fs.getStepIndex() >= startStepIndex) {
                if (collectedIdx.add(fs.getStepIndex())) {
                    result.add(fs);
                }
            }
        }

        result.sort(Comparator.comparing(ProductFlowSource::getStepIndex));
        return result;
    }

    private boolean isProcessStepType(String stepType) {
        return ScannerConstants.STEP_TYPE_PROCESS.equalsIgnoreCase(stepType)
                || ScannerConstants.STEP_TYPE_RETICLE_PROCESS.equalsIgnoreCase(stepType);
    }


    /**
     * lot 到「需要决策 stacking bond 的最后一层 layer」的 CT（天）：
     * 按工艺顺序取最后一个未绑机台的 group（boundEqp 为空），以该 group 最后一层的光标天数为准
     * （光标从 lot 当前层起算，含最后一层自身 CT）；无待决策 group 时返回 0（不贡献推演周期）。
     */
    private int lastDecisionCycleTimeDays(List<StackingBondGroupInput> groups,
                                          Map<String, Double> groupLastLayerCursor) {
        int days = 0;
        for (StackingBondGroupInput group : groups) {
            if (isBlank(group.getBoundEqp())) {
                days = (int) Math.ceil(groupLastLayerCursor.getOrDefault(group.getGroupId(), 0.0));
            }
        }
        return days;
    }

    // ==================== group 匹配 ====================
    /**
     * layer → stacking bond group 五级特异度匹配（设计说明书）：
     * 优先级 1: TECHNILOGY=* + FINISH_GOOD_ID 精确；2: TECH 精确 + FGID 模糊；
     * 3: TECH=* + FGID 模糊；4: TECH 精确 + FGID=*；5: TECH=* + FGID=*。
     * 同优先级按 ID 升序取第一条；未匹配 = free layer。
     */
    private FsoStackingLayerGroup matchStackingGroup(List<FsoStackingLayerGroup> layerGroups,
                                                     String product, String layer,
                                                     String lotTech, String stepCapability) {
        FsoStackingLayerGroup best = null;
        int bestPriority = Integer.MAX_VALUE;
        for (FsoStackingLayerGroup row : layerGroups) {
            if (row.getLayer() == null || !row.getLayer().trim().equals(layer)) {
                continue;
            }
            String techPattern = trimToNull(row.getCapability());
            String fgPattern = trimToNull(row.getFinishGoodId());
            int techMode = techPattern == null || isWildcardAll(techPattern) ? 2 : (isFuzzy(techPattern) ? 1 : 0);
            int fgMode = fgPattern == null || isWildcardAll(fgPattern) ? 2 : (isFuzzy(fgPattern) ? 1 : 0);
            // TECHNILOGY 匹配对象：lot tech 优先，兜底 step capability
            String techValue = notBlank(lotTech) ? lotTech : stepCapability;
            if (techMode == 0 && (techValue == null || !techValue.equalsIgnoreCase(techPattern))) {
                continue;
            }
            if (techMode == 1 && (techValue == null || !wildcardMatch(techPattern, techValue))) {
                continue;
            }
            if (fgMode == 0 && (product == null || !product.equals(fgPattern))) {
                continue;
            }
            if (fgMode == 1 && (product == null || !wildcardMatch(fgPattern, product))) {
                continue;
            }
            // 五级优先级表（设计文档 1~5 行）：先比 FINISH_GOOD_ID 特异度、再比 TECHNILOGY 特异度
            // （具体=0 < 模糊=1 < 通配/空=2），编码为 fgMode*10 + techMode 取最小：
            // 1:*+具体=2 < 2:具体+模糊=10 < 3:*+模糊=12 < 4:具体+*=20 < 5:*+*=22
            int priority = fgMode * 10 + techMode;
            if (priority < bestPriority
                    || (priority == bestPriority && best != null
                    && row.getId() != null && best.getId() != null && row.getId() < best.getId())) {
                best = row;
                bestPriority = priority;
            }
        }
        return best;
    }

    /**
     * 首层判定：按 FSO_STACKING_LAYER_GROUP.LAYR_USC 判断，该 layer 在所属 stacking bond group 内顺序是否最前。
     * <p>未匹配到 group 或未配置 LAYR_USC 时不判为首层；同 group 内按顺序值比较（可转数值时按数值，否则按字符串）。</p>
     */
    private boolean isFirstLayerInGroup(FsoStackingLayerGroup matched, List<FsoStackingLayerGroup> layerGroups) {
        if (matched == null || isBlank(matched.getLayrUsc()) || isBlank(matched.getStackingGroup())) {
            return false;
        }
        String minOrder = findMinLayerOrderInGroup(matched.getStackingGroup().trim(), layerGroups);
        return minOrder != null && compareLayerOrder(matched.getLayrUsc().trim(), minOrder) == 0;
    }

    /**
     * 首层冲突检测：同一 stacking group 内是否存在多个不同 layer 的 LAYR_USC 并列最小，导致首层不唯一。
     */
    private boolean hasAmbiguousFirstLayerOrder(FsoStackingLayerGroup matched, List<FsoStackingLayerGroup> layerGroups) {
        if (matched == null || isBlank(matched.getLayrUsc()) || isBlank(matched.getStackingGroup())) {
            return false;
        }
        String groupId = matched.getStackingGroup().trim();
        String minOrder = findMinLayerOrderInGroup(groupId, layerGroups);
        if (minOrder == null) {
            return false;
        }
        Set<String> firstLayers = new LinkedHashSet<>();
        for (FsoStackingLayerGroup row : layerGroups) {
            if (row == null || isBlank(row.getStackingGroup()) || isBlank(row.getLayrUsc())) {
                continue;
            }
            if (!groupId.equals(row.getStackingGroup().trim())) {
                continue;
            }
            String order = row.getLayrUsc().trim();
            if (compareLayerOrder(order, minOrder) == 0) {
                firstLayers.add(trimToEmpty(row.getLayer()));
            }
        }
        // 不同 layer 并列最前，或同一最小顺序存在不同写法时视为首层不唯一
        if (firstLayers.size() > 1) {
            return true;
        }
        // 同一 layer 但最小顺序值存在不同表示（如 1 / 01）也记为冲突
        Set<String> minOrders = new LinkedHashSet<>();
        for (FsoStackingLayerGroup row : layerGroups) {
            if (row == null || isBlank(row.getStackingGroup()) || isBlank(row.getLayrUsc())) {
                continue;
            }
            if (!groupId.equals(row.getStackingGroup().trim())) {
                continue;
            }
            String order = row.getLayrUsc().trim();
            if (compareLayerOrder(order, minOrder) == 0) {
                minOrders.add(order);
            }
        }
        return minOrders.size() > 1;
    }

    /**
     * 查找 stacking group 内最小的 LAYR_USC 顺序值。
     */
    private String findMinLayerOrderInGroup(String groupId, List<FsoStackingLayerGroup> layerGroups) {
        if (isBlank(groupId) || layerGroups == null) {
            return null;
        }
        String minOrder = null;
        for (FsoStackingLayerGroup row : layerGroups) {
            if (row == null || isBlank(row.getStackingGroup()) || isBlank(row.getLayrUsc())) {
                continue;
            }
            if (!groupId.equals(row.getStackingGroup().trim())) {
                continue;
            }
            String order = row.getLayrUsc().trim();
            if (minOrder == null || compareLayerOrder(order, minOrder) < 0) {
                minOrder = order;
            }
        }
        return minOrder;
    }

    /**
     * 比较 layer 顺序：LAYR_USC 在表里是 varchar，直接字符串比较会出现 "10" < "2"（把第 10 层误判为首层），
     * 因此先按数值解析（兼容 "1" / "1.0" 两种写法），解析失败才退回字符串比较。
     */
    private int compareLayerOrder(String left, String right) {
        Double ln = tryParseOrderNumber(left);
        Double rn = tryParseOrderNumber(right);
        if (ln != null && rn != null) {
            return Double.compare(ln, rn);
        }
        return trimToEmpty(left).compareTo(trimToEmpty(right));
    }

    private static Double tryParseOrderNumber(String value) {
        if (isBlank(value)) {
            return null;
        }
        try {
            return Double.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * LAYR_USC（stacking bond group 内层序）转 layerAbsSeq：能解析为数值时取整，否则置空并告警。
     */
    private static Integer toLayerAbsSeq(String layrUsc) {
        if (isBlank(layrUsc)) {
            return null;
        }
        Double value = tryParseOrderNumber(layrUsc);
        if (value == null) {
            log.warn("stacking bond 前处理：LAYR_USC 非数值，layerAbsSeq 置空, layrUsc:{}", layrUsc);
            return null;
        }
        return (int) Math.round(value);
    }

    // ==================== 可绑机台判定 ====================
    /**
     * 当站可用机台（设计文档 6.2.3「根据 RUNPATH 查询当站可用机台」）：
     * lot 所在站点距该 layer 站点的 flow 步数 ≤20 步内才用 RUNPATH 过滤机台
     * （该 layer 站点的 runpath 机台 ∩ 该 layer 能力机组），否则用该 layer 机组。
     * 该站点无 runpath = 未取到机台，打 ERROR 返回空（不回退、不兜底）。
     */
    private List<String> stationEqps(ProductFlowSource step, LithoLotData lotData,
                                     List<RunPathData> lotRunPath,
                                     Map<String, List<String>> eqpsByCapability,
                                     int distance) {
        List<String> capabilityEqps = eqpsByCapability.getOrDefault(
                trimToEmpty(step.getCapability()), Collections.emptyList());
        if (distance >= 0 && distance <= RUNPATH_STEP_RANGE) {
            // 20 步限制内：RUNPATH 过滤机台 = 该站点 runpath 可用机台 ∩ 该 layer 机组
            Set<String> runpathEqps = runPathEqpsOfStep(lotRunPath, step.getStepSeq());
            if (runpathEqps.isEmpty()) {
                log.error("stacking bond 前处理：站点无 runpath 可用机台, lot:{}, layer:{}, step:{}, capability:{}",
                        lotData.getLotId(), step.getLayerId(), step.getStepSeq(), step.getCapability());
                return Collections.emptyList();
            }
            // 交集为空 = 按文档要求未取到机台，返回空（不做兜底），由调用方跳过该 layer
            List<String> filtered = runpathEqps.stream().filter(capabilityEqps::contains).collect(Collectors.toList());
            if (filtered.isEmpty()) {
                log.error("stacking bond 前处理：runpath 机台与该 layer 能力机组无交集, lot:{}, layer:{}, step:{}, runpath:{}, 机组:{}",
                        lotData.getLotId(), step.getLayerId(), step.getStepSeq(), runpathEqps, capabilityEqps);
            }
            return filtered;
        }
        // 超出 20 步限制：按文档要求用该 layer 机组
        List<String> capabilityOnly = new ArrayList<>(capabilityEqps);
        if (capabilityOnly.isEmpty()) {
            log.error("stacking bond 前处理：layer 能力机组为空（超出 {} 步，无法用 runpath 过滤）, lot:{}, layer:{}, step:{}, capability:{}",
                    RUNPATH_STEP_RANGE, lotData.getLotId(), step.getLayerId(), step.getStepSeq(), step.getCapability());
        }
        return capabilityOnly;
    }

    private Map<Integer, Integer> buildStepOrdinal(List<ProductFlowSource> templateFlow) {
        Map<Integer, Integer> ordinal = new HashMap<>();
        int seq = 0;
        for (ProductFlowSource fs : templateFlow) {
            if (fs == null || fs.getStepIndex() == null) {
                continue;
            }
            if (!ordinal.containsKey(fs.getStepIndex())) {
                ordinal.put(fs.getStepIndex(), ++seq);
            }
        }
        return ordinal;
    }

    private int resolveStepDistance(Map<Integer, Integer> stepOrdinal, int currentOrdinal,
                                    int currentStepIndex, Integer targetStepIndex) {
        if (targetStepIndex == null) {
            return Integer.MAX_VALUE;
        }
        Integer targetOrdinal = stepOrdinal.get(targetStepIndex);
        if (currentOrdinal > 0 && targetOrdinal != null) {
            return targetOrdinal - currentOrdinal;
        }
        return targetStepIndex - currentStepIndex;
    }

    /**
     * 首层可绑机台（设计文档 2.1）：首层配置 STACKING_EQP（lotType/prodId/layer 通配）∩ RUNPATH 当站可用机台。
     * 配置未命中或交集为空 = 按文档要求未取到机台，返回空（不做兜底）。
     */
    private List<String> firstLayerCandidates(LithoLotData lotData, String layer, List<String> stationEqps,
                                              List<LithoReticleFirstLayerUserConfig> configs) {
        Set<String> configured = new LinkedHashSet<>();
        for (LithoReticleFirstLayerUserConfig row : configs) {
            if (row.getLayer() == null || !row.getLayer().trim().equals(layer)) {
                continue;
            }
            if (!wildcardMatch(trimToNull(row.getProdId()), lotData.getProduct())) {
                continue;
            }
            if (!wildcardMatch(trimToNull(row.getLotType()), lotData.getLotType())) {
                continue;
            }
            if (notBlank(row.getStackingEqp())) {
                configured.add(row.getStackingEqp().trim());
            }
        }
        if (configured.isEmpty()) {
            // 首层配置未命中：按文档要求未取到机台，返回空（不做兜底）
            log.error("stacking bond 前处理：首层 layer 未命中 LITHO_RETICLE_FIRST_LAYER_USER_CONFIG 配置, lot:{}, layer:{}, lotType:{}, product:{}",
                    lotData.getLotId(), layer, lotData.getLotType(), lotData.getProduct());
            return Collections.emptyList();
        }
        // STACKING_EQP ∩ 当站可用机台；20 步判定已在 stationEqps 内完成
        // （≤20 步取 runpath∩机组，超限或 distance<0 取该层机组），此处无需再判距离。
        // 交集为空 = 未取到机台，返回空（不做兜底）
        List<String> result = configured.stream().filter(stationEqps::contains).collect(Collectors.toList());
        if (result.isEmpty()) {
            log.error("stacking bond 前处理：STACKING_EQP 与当站可用机台无交集, lot:{}, layer:{}, stackingEqp:{}, 当站可用机台:{}",
                    lotData.getLotId(), layer, configured, stationEqps);
        }
        return result;
    }

    /**
     * 第三步：free layer 可绑机台（设计文档 6.2.3）
     * PS：不区分 group 内/外，不查 PE 配置，当站可选机台 ∩ RUNPATH；
     * SN：group 内以紧邻上一层 layer 的绑定机台（PRE_TOOL，单值）查 LITHO_PE_SETUP_RUNPATH_CONFIG，
     *     PARA_ENABLE=true 取 NEW_TOOL ∩ 当站可用机台，false 取当站可用机台；
     *     group 外或上层未绑定时 PRE_TOOL 为空，按 prodId/stage 取兜底行；统一叠加 20 步 RUNPATH 过滤。
     */
    private List<String> freeLayerCandidates(boolean inGroup, ProductFlowSource step, String product, String stage,
                                             String preTool,
                                             List<LithoPeSetupRunpathConfig> peRunpathConfigs,
                                             LithoLotData lotData, List<RunPathData> lotRunPath,
                                             Map<String, List<String>> eqpsByCapability, int distance) {
        // ===== 判断当前 flow 是 PS 还是 SN（FABSITE） =====
        if (isPsFlow(step)) {
            // PS逻辑：当站可选机台 ∩ RUNPATH 可用机台（含 20 步限制）
            return stationEqps(step, lotData, lotRunPath, eqpsByCapability, distance);
        }
        // SN逻辑：仅 group 内且上一层已绑定时才按 PRE_TOOL 过滤
        List<String> stationEqpList = stationEqps(step, lotData, lotRunPath, eqpsByCapability, distance);
        String usePreTool = inGroup ? trimToNull(preTool) : null;
        if (inGroup && usePreTool == null) {
            // 业务口径：group 内 free layer 取不到 PRE_TOOL 属异常，打 ERROR 便于排查（仍按 prodId/stage 兜底行匹配）
            log.error("stacking bond 前处理：group 内 free layer 的 PRE_TOOL 为空（上一层未绑定、为 free layer 或候选为空导致传递中断）, lot:{}, layer:{}, step:{}, stage:{}",
                    lotData.getLotId(), step.getLayerId(), step.getStepSeq(), stage);
        }
        LithoPeSetupRunpathConfig matchedConfig = matchPeRunpathConfig(peRunpathConfigs, product, stage, usePreTool);
        return applyPeConfig(matchedConfig, stationEqpList, step, lotData);
    }

    private List<String> applyPeConfig(LithoPeSetupRunpathConfig matchedConfig, List<String> stationEqpList,
                                       ProductFlowSource step, LithoLotData lotData) {
        if (matchedConfig != null && "true".equalsIgnoreCase(trimToEmpty(matchedConfig.getParaEnable()))) {
            List<String> newTools = splitTools(matchedConfig.getNewTool());
            List<String> result = newTools.stream()
                    .filter(stationEqpList::contains).collect(Collectors.toList());
            if (result.isEmpty()) {
                // 业务口径：NEW_TOOL ∩ 当站可用机台 为空属异常，打 ERROR 后退回空（不做兜底）
                log.error("stacking bond 前处理：NEW_TOOL 与当站可用机台交集为空, lot:{}, layer:{}, step:{}, newTool:{}, 当站可用机台:{}",
                        lotData.getLotId(), step.getLayerId(), step.getStepSeq(),
                        trimToNull(matchedConfig.getNewTool()), stationEqpList);
            }
            return result;
        }
        return stationEqpList;
    }

    /** flow 类别判定（source_product_flow.FABSITE）：含 SN → SN flow；否则按 PS 处理（含空值兜底） */
    private boolean isPsFlow(ProductFlowSource step) {
        return !trimToEmpty(step.getFabSite()).toUpperCase().contains("SN");
    }

    /** PE setup runpath 配置匹配：prodId/stageId 通配 + PRE_TOOL（精确优先，其次 PRE_TOOL 为空的兜底行） */
    private LithoPeSetupRunpathConfig matchPeRunpathConfig(List<LithoPeSetupRunpathConfig> configs,
                                                           String product, String stage, String preTool) {
        LithoPeSetupRunpathConfig fallback = null;
        for (LithoPeSetupRunpathConfig row : configs) {
            if (!wildcardMatch(trimToNull(row.getProdId()), product)) {
                continue;
            }
            if (notBlank(row.getStageId()) && !row.getStageId().trim().equals(trimToEmpty(stage))) {
                continue;
            }
            if (notBlank(preTool) && notBlank(row.getPreTool())) {
                if (row.getPreTool().trim().equals(preTool)) {
                    return row;
                }
                continue;
            }
            if (fallback == null) {
                fallback = row;
            }
        }
        return fallback;
    }

    // ==================== 时间分组（设计文档 Step 1） ====================
    /**
     * 光标推进：占用天数向上取整（跨天时不足一天按一天占位）。
     */
    private double advanceCursor(double cursor, double occupiedDays) {
        return cursor + Math.ceil(occupiedDays);
    }

    /**
     * 片数落天（设计文档 Step 1 注：scanner step 跨天时按分割比例记录两天分别处理的片数）：
     * 占用 span = ceil(占用天数) 天，前 span-1 天各占 1 天、末日取小数部分，
     * 片数按各天占用比例累计后向下取整、余数归末日，保证整数片数且总和不变。
     * <p>TODO(待产品确认，暂不改)：业务口径为“第一天按当天剩余时长占比、第二天占剩余”
     * （如光标落在当天 0.4 天处、CT=1 天 → 第一天 60%、第二天 40%）；
     * 当前实现从 floor(cursor) 起算、span=ceil(occupiedDays)，会把整个 CT 从当天天初铺开
     * （上例全部落第 0 天）。确认后改为逐天切片：每天占用 = min(day+1, endCursor) - max(day, cursor)。</p>
     */
    private Map<Integer, Double> splitWaferByDay(Integer waferCount, double cursor, double occupiedDays) {
        Map<Integer, Double> result = new TreeMap<>();
        int wafers = waferCount == null ? 0 : waferCount;
        if (wafers <= 0) {
            return result;
        }
        int startDay = (int) Math.floor(cursor);
        int span = (int) Math.ceil(occupiedDays);
        if (span <= 1) {
            // 不足一天或恰为一天：全部落在光标所在天
            result.put(startDay, (double) wafers);
            return result;
        }
        // 各天占用比例：前 span-1 天各 1 天，末日为小数部分（整数占用时按 1 天）
        double lastPortion = occupiedDays - (span - 1);
        if (lastPortion <= 0 || lastPortion > 1) {
            lastPortion = 1.0;
        }
        double totalPortion = (span - 1) + lastPortion;
        int assigned = 0;
        double cumulative = 0.0;
        for (int i = 0; i < span; i++) {
            cumulative += i == span - 1 ? lastPortion : 1.0;
            int cumPcs = (int) Math.floor(wafers * cumulative / totalPortion + 1e-9);
            int pcs = cumPcs - assigned;
            if (pcs > 0) {
                result.put(startDay + i, (double) pcs);
            }
            assigned = cumPcs;
        }
        return result;
    }

    // ==================== group 分段聚合 ====================
    private static class GroupBuilderBag {
        private final Map<String, GroupBuilder> builders = new LinkedHashMap<>();

        void append(FsoStackingLayerGroup matched, String layer,
                    List<String> candidates, String boundEqp, double ctMinutes, Double remainCt,
                    Map<Integer, Double> dayWaferCounts, Map<Integer, String> dayReticleId) {
            builders.computeIfAbsent(matched.getStackingGroup(), GroupBuilder::new)
                    .append(matched, layer, candidates, boundEqp, ctMinutes, remainCt, dayWaferCounts, dayReticleId);
        }

        boolean isEmpty() {
            return builders.isEmpty();
        }

        List<StackingBondGroupInput> buildGroups() {
            List<StackingBondGroupInput> groups = new ArrayList<>();
            for (GroupBuilder builder : builders.values()) {
                groups.add(builder.build());
            }
            return groups;
        }
    }

    private static class GroupBuilder {
        private final String groupId;
        private final List<StackingBondLayerInput> layers = new ArrayList<>();
        private String boundEqp;
        private String layerStart;
        private String layerEnd;

        GroupBuilder(String groupId) {
            this.groupId = groupId;
        }

        void append(FsoStackingLayerGroup matchedRow, String layer,
                    List<String> candidates, String boundEqp,
                    double ctMinutes, Double remainCt,
                    Map<Integer, Double> dayWaferCounts, Map<Integer, String> dayReticleId) {
            StackingBondLayerInput exist = findLayer(layer);
            if (exist == null) {
                layers.add(StackingBondLayerInput.builder()
                        .layerSeq(layer)
                        // layerAbsSeq = 该 layer 所属行的 LAYR_USC（组内层序），非 flow 绝对站点号
                        .layerAbsSeq(matchedRow == null ? null : toLayerAbsSeq(matchedRow.getLayrUsc()))
                        .stackBondGroupId(groupId)
                        .candidateEqps(new ArrayList<>(candidates))
                        .cycleTimeMinutes(ctMinutes)
                        .remainCtMinutes(remainCt)
                        .dayWaferCounts(dayWaferCounts)
                        .dayReticleId(dayReticleId)
                        .build());
            } else {
                // 同 group 内同一 layer 再次出现：候选取交集 + 同天片数累加 + CT 累加
                List<String> merged = intersectEqps(exist.getCandidateEqps(), candidates);
                if (merged.isEmpty()) {
                    log.warn("stacking bond 前处理：同一 layer 多次出现的候选机台交集为空, group:{}, layer:{}",
                            groupId, layer);
                }
                exist.setCandidateEqps(merged);
                exist.setCycleTimeMinutes(exist.getCycleTimeMinutes() + ctMinutes);
                if (exist.getRemainCtMinutes() == null && remainCt != null) {
                    exist.setRemainCtMinutes(remainCt);
                }
                exist.setDayWaferCounts(mergeDayWafer(exist.getDayWaferCounts(), dayWaferCounts));
                exist.setDayReticleId(mergeDayReticle(exist.getDayReticleId(), dayReticleId));
            }
            if (this.boundEqp == null && notBlank(boundEqp)) {
                this.boundEqp = boundEqp;
            }
            if (layerStart == null) {
                layerStart = layer;
            }
            layerEnd = layer;
        }

        private StackingBondLayerInput findLayer(String layer) {
            for (StackingBondLayerInput input : layers) {
                if (layer != null && layer.equals(input.getLayerSeq())) {
                    return input;
                }
            }
            return null;
        }

        StackingBondGroupInput build() {
            // group 候选 = 组内各 layer（已按 layer 合并后的）候选并集
            Set<String> candidateSet = new LinkedHashSet<>();
            for (StackingBondLayerInput input : layers) {
                if (input.getCandidateEqps() != null) {
                    candidateSet.addAll(input.getCandidateEqps());
                }
            }
            return StackingBondGroupInput.builder()
                    .groupId(groupId)
                    .boundEqp(boundEqp)
                    .candidateEqps(new ArrayList<>(candidateSet))
                    .layerStart(layerStart)
                    .layerEnd(layerEnd)
                    .layers(layers)
                    .build();
        }
    }

    // ==================== 工具方法 ====================
    private Set<String> collectTargetRunpathEqps(LithoLotData lotData) {
        Map<Integer, Step> lotFlow = lotData.getLotFlow();
        if (lotFlow == null || lotFlow.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> eqps = new LinkedHashSet<>();
        // 与主排程口径一致：子机台不参与排程
        Set<String> subEqpIds = loadSubEqpIds();
        for (Step step : lotFlow.values()) {
            if (step != null && step.getEqpList() != null) {
                step.getEqpList().keySet().stream()
                        .filter(eqpId -> eqpId != null && !subEqpIds.contains(eqpId.trim()))
                        .forEach(eqps::add);
            }
        }
        return eqps;
    }
    // 注意：runPathDataList 是全量缓存（业务已确认），因此不能只按 stepSeq 筛选，须先用 product 四字段与 lot 关联；
    // 若后续改为“按 lot 拉取 20 站内通路”，可切换到本方法内的方案 A（只按 stepSeq 筛选）。
    private List<RunPathData> loadLotRunPath(LithoLotData lotData) {
        try {
            List<RunPathData> all = localCacheRepository.loadRunPathMergeElrListCacheByLotId(lotData.getLotId());
            if (all == null || all.isEmpty()) {
                log.error("stacking bond 前处理：runpath 为空, lot:{}, product:{}", lotData.getLotId(), lotData.getProduct());
                return Collections.emptyList();
            }
            // ==================== 两种写法二选一，下方为当前生效方案 ====================
            // 方案 A（备选）：仅在 runPathDataList 改为“单 lot 20 站内通路”时启用。
            //   直接跳过四字段关联，交由 runPathEqpsOfStep(stepSeq) 按 stepSeq 取机台；
            //   启用后 sameOrBlank 不再被调用，可一并删除。
            // List<RunPathData> lotRunPath = all.stream()
            //         .filter(r -> r != null)
            //         .collect(Collectors.toList());
            // 方案 B（当前生效）：runPathDataList 是全量缓存，按 product 四字段与 lot 关联；
            //   runpath 侧字段缺值视为通配（否则整份缓存会被过滤空）。
            List<RunPathData> lotRunPath = all.stream()
                    .filter(r -> r != null
                            && sameOrBlank(lotData.getProduct(), r.getProduct())
                            && sameOrBlank(lotData.getProductVersion(), r.getProductVersion())
                            && sameOrBlank(lotData.getPlan(), r.getPlan())
                            && sameOrBlank(lotData.getPlanVersion(), r.getPlanVersion()))
                    .collect(Collectors.toList());
            if (lotRunPath.isEmpty()) {
                log.error("stacking bond 前处理：lot 未匹配到 runpath, lot:{}, product:{}, productVersion:{}, plan:{}, planVersion:{}",
                        lotData.getLotId(), lotData.getProduct(), lotData.getProductVersion(),
                        lotData.getPlan(), lotData.getPlanVersion());
            }
            return lotRunPath;
        } catch (Exception e) {
            log.error("stacking bond 前处理：获取 runpath 失败, lot:{}", lotData.getLotId(), e);
            return Collections.emptyList();
        }
    }

    private Set<String> runPathEqpsOfStep(List<RunPathData> lotRunPath, String stepSeq) {
        if (lotRunPath == null || lotRunPath.isEmpty() || isBlank(stepSeq)) {
            return Collections.emptySet();
        }
        // 与主排程口径一致：runpath 机台需剔除子机台（SOURCE_EQP_INFO 中 PHOTO 机台 eqpId 含 SB/TB）
        Set<String> subEqpIds = loadSubEqpIds();
        return lotRunPath.stream()
                .filter(r -> r != null && stepSeq.trim().equals(trimToEmpty(r.getStepSeq()))
                        && notBlank(r.getEqpId()))
                .map(r -> r.getEqpId().trim())
                .filter(eqpId -> !subEqpIds.contains(eqpId))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * lot 字段与 runpath 字段匹配：runpath 侧缺值视为通配（全量缓存中部分行可能不带 product/plan 维度）。
     * <p>【备选写法】严格匹配（runpath 侧为空即视为不匹配），仅在确认 runpath 数据四字段必然齐全时使用：
     * return isBlank(lotValue) || trimToEmpty(lotValue).equals(runPathValue);</p>
     */
    private boolean sameOrBlank(String lotValue, String runPathValue) {
        if (isBlank(runPathValue)) {
            return true;
        }
        return isBlank(lotValue) || trimToEmpty(lotValue).equals(runPathValue.trim());
    }

    private Map<String, List<String>> loadEqpsByCapability() {
        try {
            List<SourceEqpInfo> eqps = sourceEqpInfoMapper.selectList(null);
            if (eqps == null) {
                return Collections.emptyMap();
            }
            // 与主排程口径一致：子机台不参与排程，机组内直接剔除
            Set<String> subEqpIds = loadSubEqpIds();
            return eqps.stream()
                    .filter(e -> notBlank(e.getCapability()) && notBlank(e.getEqpId()))
                    .filter(e -> !subEqpIds.contains(e.getEqpId().trim()))
                    .collect(Collectors.groupingBy(
                            e -> e.getCapability().trim(),
                            Collectors.mapping(e -> e.getEqpId().trim(), Collectors.toList())));
        } catch (Exception e) {
            log.error("stacking bond 前处理：查询机台能力组失败", e);
            return Collections.emptyMap();
        }
    }

    /**
     * 子机台ID集合：SOURCE_EQP_INFO 中 EQP_TYPE='PHOTO' 且 eqpId 含 SB/TB 的机台，
     * 与主排程（LithoLotData#fillLotFlowInfoByRunPath）保持同一口径，候选机台需全部剔除。
     * 注：LocalCacheRepository 内已做进程级缓存，此处仅做防御性异常处理。
     */
    private Set<String> loadSubEqpIds() {
        try {
            List<String> subEqpIdList = localCacheRepository.loadSubEqpIdList(lithoSchedulingMapper);
            if (subEqpIdList == null || subEqpIdList.isEmpty()) {
                return Collections.emptySet();
            }
            return subEqpIdList.stream()
                    .filter(StackingBondPreprocessorImpl::notBlank)
                    .map(String::trim)
                    .collect(Collectors.toSet());
        } catch (Exception e) {
            log.error("stacking bond 前处理：查询子机台列表失败（按无子机台处理）", e);
            return Collections.emptySet();
        }
    }

    private double resolveCtMinutes(ProductFlowSource step) {
        if (step.getCycleTime() != null && step.getCycleTime() > 0) {
            return step.getCycleTime();
        }
        if (step.getDCycleTime() != null && step.getDCycleTime() > 0) {
            return step.getDCycleTime();
        }
        if (step.getProcessTime() != null && step.getProcessTime() > 0) {
            return step.getProcessTime();
        }
        return 0;
    }

    private boolean isScannerCapability(String capability) {
        if (isBlank(capability)) {
            return false;
        }
        for (String scanner : ScannerConstants.SCANNER_CAPABILITY) {
            if (capability.contains(scanner)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 同 layer 的 free layer 再次出现时合并：候选机台取交集、同天片数累加、CT 累加，
     * remainCt 取首个非空值（保证一个 layer 只有一条记录）。
     */
    private static void mergeFreeLayer(String lotId, StackingBondFreeLayerInput exist, String layer,
                                       List<String> candidates, double ctMinutes, Double remainCt,
                                       Map<Integer, Double> dayWaferCounts, Map<Integer, String> dayReticleId) {
        List<String> merged = intersectEqps(exist.getCandidateEqps(), candidates);
        if (merged.isEmpty()) {
            // 业务口径：候选为空属异常（该记录会被下游丢弃），打 ERROR
            log.error("stacking bond 前处理：同一 free layer 多次出现的候选机台交集为空，该记录将被丢弃, lot:{}, layer:{}",
                    lotId, layer);
        }
        exist.setCandidateEqps(merged);
        exist.setCycleTimeMinutes(exist.getCycleTimeMinutes() + ctMinutes);
        if (exist.getRemainCtMinutes() == null && remainCt != null) {
            exist.setRemainCtMinutes(remainCt);
        }
        exist.setDayWaferCounts(mergeDayWafer(exist.getDayWaferCounts(), dayWaferCounts));
        exist.setDayReticleId(mergeDayReticle(exist.getDayReticleId(), dayReticleId));
    }

    /** 同 layer 合并时补齐 group 信息（先以“未匹配 group”出现、后以改判层出现时可补上） */
    private static void fillFreeLayerGroupInfo(StackingBondFreeLayerInput exist, FsoStackingLayerGroup matchedRow) {
        if (matchedRow == null) {
            return;
        }
        if (exist.getLayerAbsSeq() == null) {
            exist.setLayerAbsSeq(toLayerAbsSeq(matchedRow.getLayrUsc()));
        }
        if (exist.getStackBondGroupId() == null) {
            exist.setStackBondGroupId(matchedRow.getStackingGroup());
        }
    }

    /** 候选机台取交集（保持 left 顺序） */
    private static List<String> intersectEqps(List<String> left, List<String> right) {
        if (left == null || left.isEmpty() || right == null || right.isEmpty()) {
            return Collections.emptyList();
        }
        return left.stream().filter(right::contains).collect(Collectors.toList());
    }

    /** 同天片数累加 */
    private static Map<Integer, Double> mergeDayWafer(Map<Integer, Double> target, Map<Integer, Double> added) {
        Map<Integer, Double> merged = new TreeMap<>();
        if (target != null) {
            merged.putAll(target);
        }
        if (added != null) {
            added.forEach((day, pcs) -> merged.merge(day, pcs, Double::sum));
        }
        return merged;
    }

    /**
     * 按落天的天把当层 reticle 记入该天（光标推演到哪天就填哪天，仅含有片数的天）；
     * reticle 为空则不填。
     * <p>TODO(待产品确认，暂不改)：跨天 reticle 相同已确认；待定的是 0 片的天是否也要占 reticle
     * （建议按占用天全填，而非只填有片数的天）。</p>
     */
    private static Map<Integer, String> fillDayReticle(String reticleId, Set<Integer> days) {
        Map<Integer, String> result = new TreeMap<>();
        if (reticleId == null || days == null || days.isEmpty()) {
            return result;
        }
        for (Integer day : days) {
            if (day != null) {
                result.put(day, reticleId);
            }
        }
        return result;
    }

    /** 同天 reticle 合并：保留首个非空值，同天出现不同 reticle 时告警 */
    private static Map<Integer, String> mergeDayReticle(Map<Integer, String> target, Map<Integer, String> added) {
        Map<Integer, String> merged = new TreeMap<>();
        if (target != null) {
            merged.putAll(target);
        }
        if (added != null) {
            added.forEach((day, reticleId) -> {
                if (reticleId == null) {
                    return;
                }
                String exist = merged.putIfAbsent(day, reticleId);
                if (exist != null && !exist.equals(reticleId)) {
                    log.warn("stacking bond 前处理：同一天出现多个 reticle, day:{}, 已存在:{}, 后出现:{}",
                            day, exist, reticleId);
                }
            });
        }
        return merged;
    }

    private String buildModelVersion(TaskInfo taskInfo, LocalDateTime schedulingTime) {
        String version = "SB_" + VERSION_FORMAT.format(schedulingTime);
        if (taskInfo != null && notBlank(taskInfo.getSessionId())) {
            String sessionId = taskInfo.getSessionId();
            version = version + "_" + (sessionId.length() > 8 ? sessionId.substring(0, 8) : sessionId);
        }
        return version;
    }

    private <T> List<T> selectActive(com.baomidou.mybatisplus.core.mapper.BaseMapper<T> mapper,
                                     java.util.function.Function<T, Integer> isDeleteGetter,
                                     java.util.function.Function<T, String> orderGetter) {
        try {
            List<T> list = mapper.selectList(null);
            if (list == null) {
                return Collections.emptyList();
            }
            return list.stream()
                    .filter(item -> isDeleteGetter.apply(item) == null || isDeleteGetter.apply(item) == 0)
                    .sorted(Comparator.comparing(item -> orderGetter.apply(item) == null ? "" : orderGetter.apply(item),
                            Comparator.naturalOrder()))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.warn("stacking bond 前处理：配置表查询失败（按空配置处理）", e);
            return Collections.emptyList();
        }
    }

    private List<String> splitTools(String tools) {
        if (isBlank(tools)) {
            return Collections.emptyList();
        }
        return Arrays.stream(tools.split("[;,]"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }

    private boolean wildcardMatch(String pattern, String value) {
        if (pattern == null || isWildcardAll(pattern)) {
            return true;
        }
        if (value == null) {
            return false;
        }
        if (isFuzzy(pattern)) {
            String regex = pattern.replace("%", ".*").replace("*", ".*");
            return value.matches("(?i)" + regex + "$") || value.toUpperCase().startsWith(pattern.toUpperCase()
                    .replace("%", "").replace("*", ""));
        }
        return value.equalsIgnoreCase(pattern);
    }

    private boolean isFuzzy(String pattern) {
        return pattern.contains("*") || pattern.contains("%");
    }

    private boolean isWildcardAll(String pattern) {
        return "*".equals(pattern) || "%".equals(pattern);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String trimToNull(String s) {
        return isBlank(s) ? null : s.trim();
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

}
