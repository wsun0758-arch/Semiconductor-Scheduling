package com.litho.scheduler.application;

import com.litho.scheduler.domain.*;
import com.litho.scheduler.engine.lot.LotSchedulerEngine;
import com.litho.scheduler.engine.preprocess.ModelPreprocess;
import com.litho.scheduler.engine.qt.QtCheckEngine;
import com.litho.scheduler.port.DataInterfaceStruct;
import com.litho.scheduler.port.ObjectLoader;
import com.litho.scheduler.port.ResultsToDf;
import com.litho.scheduler.util.*;
import java.util.*;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class MainScheduler {

    private MainScheduler() {}

    private static int pullCount = 0;

    public static List<List<Lot>> buildLotInternalLevel(ObjectLoader objLoader) {
        int lotTotal = objLoader != null ? objLoader.lots.size() : 0;
        log.info("buildLotInternalLevel entry: lotTotal={}", lotTotal);
        if (objLoader == null) log.error("buildLotInternalLevel 入参 objLoader 为 null, lotTotal=0");
        Map<Integer, List<Lot>> levelLots = new LinkedHashMap<>();
        for (Lot lot : objLoader.lots.values()) {
            if (lot.isFix()) {
                levelLots.computeIfAbsent(0, k -> new ArrayList<>()).add(lot);
                continue;
            }
            levelLots.computeIfAbsent(lot.getPriority(), k -> new ArrayList<>()).add(lot);
        }
        log.info("buildLotInternalLevel: priority levels={}", levelLots.size());
        List<List<Lot>> newLevelLots = new ArrayList<>();
        for (int i = 0; i < 16; i++) newLevelLots.add(new ArrayList<>());
        for (var entry : levelLots.entrySet()) {
            int level = entry.getKey();
            if (level < 0 || level + 10 >= 16) {
                log.error(
                    "buildLotInternalLevel 索引风险: level={}, level+10={}, lotTotal={}",
                    level,
                    level + 10,
                    lotTotal
                );
                throw new IllegalStateException("buildLotInternalLevel level 越界: level=" + level);
            }
            List<Lot> scannerCurrent = new ArrayList<>(),
                barcPurgeCurrent = new ArrayList<>(),
                coming = new ArrayList<>();
            for (Lot lot : entry.getValue()) {
                if (lot.isScannerWaitForPrepare()) scannerCurrent.add(lot);
                else if (
                    lot.isBarcStepLot() ||
                    ("N".equals(lot.getNtoType()) && "1-0".equals(String.valueOf(lot.getPriority())))
                ) barcPurgeCurrent.add(lot);
                else coming.add(lot);
            }
            scannerCurrent = rearrangeLevelLots(scannerCurrent);
            barcPurgeCurrent = rearrangeLevelLots(barcPurgeCurrent);
            coming = rearrangeLevelLots(coming);
            newLevelLots.get(level).addAll(scannerCurrent);
            newLevelLots.get(level == 0 ? 0 : level + 5).addAll(barcPurgeCurrent);
            newLevelLots.get(level == 0 ? 0 : level + 10).addAll(coming);
        }
        log.info("buildLotInternalLevel exit: levels={}", newLevelLots.size());
        return newLevelLots;
    }

    public static List<Lot> rearrangeLevelLots(List<Lot> lotsVector) {
        lotsVector.sort((a, b) -> Integer.compare(a.getMaxRemainQt(), b.getMaxRemainQt()));
        return bundleLotsByReticle(lotsVector);
    }

    public static List<List<Lot>> reorderingLotsInLevel(List<List<Lot>> levelLots) {
        if (!ModelConfig.IS_INSERT_LARGET_LOTS) return levelLots;
        log.info(
            "LOWER_WAFER_LIMIT = {}, UPPER_WAFER_LIMIT = {}, CONSECUTIVE_SMALL_LOT_LIMIT = {}",
            ModelConfig.LOWER_WAFER_LIMIT,
            ModelConfig.UPPER_WAFER_LIMIT,
            ModelConfig.CONSECUTIVE_SMALL_LOT_LIMIT
        );
        Map<Integer, List<LotPos>> originalPos = new LinkedHashMap<>();
        for (int levelId = 1; levelId <= 5; levelId++) {
            originalPos.put(levelId, new ArrayList<>());
            List<Lot> singleLevelLots = levelLots.get(levelId);
            for (int idx = 0; idx < singleLevelLots.size(); idx++) {
                Lot lot = singleLevelLots.get(idx);
                boolean isValid = true;
                List<String> eqpList = new ArrayList<>();
                if (lot.getLotFlow().isEmpty()) isValid = false;
                else {
                    int minAbs = Integer.MAX_VALUE;
                    try {
                        for (String abs : lot.getLotFlow().keySet())
                            minAbs = Math.min(minAbs, Integer.parseInt(abs));
                    } catch (NumberFormatException e) {
                        log.error(
                            "reorderingLotsInLevel 步骤序号解析失败: levelId={}, idx={}, lotId={}, 异常: {}",
                            levelId,
                            idx,
                            lot.getLotId(),
                            e.getMessage(),
                            e
                        );
                        throw e;
                    }
                    String strAbsStep = String.valueOf(minAbs);
                    Step step = lot.getLotFlow().get(strAbsStep);
                    if (step.getEqpList() != null) eqpList.addAll(step.getEqpList().keySet());
                    if (eqpList.isEmpty()) isValid = false;
                }
                originalPos
                    .get(levelId)
                    .add(
                        new LotPos(
                            levelId,
                            idx,
                            lot.getLotId(),
                            isValid,
                            lot.getWaferCount() <= ModelConfig.LOWER_WAFER_LIMIT,
                            lot.getWaferCount() >= ModelConfig.UPPER_WAFER_LIMIT,
                            eqpList,
                            false
                        )
                    );
            }
        }
        Map<Integer, List<int[]>> newPos = new LinkedHashMap<>();
        Map<String, Integer> eqpConsecutiveSmallLotCount = new LinkedHashMap<>();
        for (int levelId = 1; levelId <= 5; levelId++) {
            newPos.put(levelId, new ArrayList<>());
            if (levelLots.get(levelId).isEmpty()) continue;
            for (int idx = 0; idx < levelLots.get(levelId).size(); idx++) {
                LotPos pos = originalPos.get(levelId).get(idx);
                if (pos.isTraversed) continue;
                pos.isTraversed = true;
                newPos.get(levelId).add(new int[] { levelId, idx });
                if (!pos.isValid) continue;
                for (String eqpId : pos.scannerList) {
                    if (pos.isSmall) eqpConsecutiveSmallLotCount.merge(eqpId, 1, Integer::sum);
                    else eqpConsecutiveSmallLotCount.put(eqpId, 0);
                }
                for (String eqpId : pos.scannerList) {
                    if (
                        eqpConsecutiveSmallLotCount.getOrDefault(eqpId, 0) >=
                        ModelConfig.CONSECUTIVE_SMALL_LOT_LIMIT
                    ) {
                        // Level 1 is urgent. Keep its lots within the same level.
                        int lvlLimit = levelId == 1 ? 2 : 6;
                        boolean insertFlag = false;
                        for (
                            int subseqLvlId = levelId;
                            subseqLvlId < lvlLimit && !insertFlag;
                            subseqLvlId++
                        ) {
                            int idxStart = subseqLvlId == levelId ? idx + 1 : 0;
                            List<Lot> subseqLots = levelLots.get(subseqLvlId);
                            for (int nxtIdx = idxStart; nxtIdx < subseqLots.size(); nxtIdx++) {
                                LotPos nxt = originalPos.get(subseqLvlId).get(nxtIdx);
                                if (
                                    !nxt.isTraversed &&
                                    nxt.isValid &&
                                    nxt.isLarge &&
                                    nxt.scannerList.contains(eqpId)
                                ) {
                                    insertFlag = true;
                                    nxt.isTraversed = true;
                                    newPos.get(levelId).add(new int[] { subseqLvlId, nxtIdx });
                                    for (String largeLotEqp : nxt.scannerList)
                                        eqpConsecutiveSmallLotCount.put(largeLotEqp, 0);
                                    break;
                                }
                            }
                        }
                    }
                }
            }
            log.info("level {} before wafer_count mix, total lot {}", levelId, levelLots.get(levelId).size());
            List<Lot> reordered = new ArrayList<>();
            int[] currentPair = null;
            try {
                for (int[] pair : newPos.get(levelId)) {
                    currentPair = pair;
                    reordered.add(levelLots.get(pair[0]).get(pair[1]));
                }
            } catch (IndexOutOfBoundsException e) {
                log.error(
                    "reorderingLotsInLevel 重组数组越界: levelId={}, pair=[{},{}], 异常: {}",
                    levelId,
                    currentPair == null ? -1 : currentPair[0],
                    currentPair == null ? -1 : currentPair[1],
                    e.getMessage(),
                    e
                );
                throw e;
            }
            levelLots.set(levelId, reordered);
            log.info("after wafer_count mix, total lot {}", levelLots.get(levelId).size());
        }
        return levelLots;
    }

    public static List<Lot> bundleLotsByReticle(List<Lot> lotsVector) {
        Map<String, List<Lot>> lotReticleGroup = new LinkedHashMap<>();
        for (Lot lot : lotsVector) {
            if (lot.getReticleId() == null) continue;
            lotReticleGroup.computeIfAbsent(lot.getReticleId(), k -> new ArrayList<>()).add(lot);
        }
        List<Lot> newLotsVector = new ArrayList<>();
        for (Lot lot : lotsVector) {
            if (newLotsVector.contains(lot)) continue;
            newLotsVector.add(lot);
            if (lotReticleGroup.containsKey(lot.getReticleId())) for (Lot groupLot : lotReticleGroup.get(
                lot.getReticleId()
            ))
                if (!groupLot.getLotId().equals(lot.getLotId())) newLotsVector.add(groupLot);
        }
        return newLotsVector;
    }

    public static Map<String, Step> unionTasks(ObjectLoader objectLoader) {
        Map<String, Step> tasks = new LinkedHashMap<>();
        for (Equipment machine : objectLoader.machines.values())
            if (machine.getAllAssignedTasks() != null) for (Step task : machine.getAllAssignedTasks())
                tasks.put(ModelUtils.taskNameFormat(task.getLotId(), task.getStepAbsSeq()), task);
        return tasks;
    }

    public static int calTotalStartTime(ObjectLoader objectLoader) {
        int totalStartTime = 0;
        for (Equipment machine : objectLoader.machines.values()) {
            if (machine.getAllAssignedTasks() == null) continue;
            for (Step task : machine.getAllAssignedTasks()) totalStartTime += task.getStartTime();
        }
        return totalStartTime;
    }

    public static Map<String, Integer> calHintPrecedence(ObjectLoader objectLoader) {
        Map<String, Integer> hintPrecedence = new LinkedHashMap<>();
        for (Equipment machine : objectLoader.machines.values()) {
            if (machine.getAllAssignedTasks() == null) continue;
            List<Step> tasks = machine.getAllAssignedTasks();
            for (int i = 0; i < tasks.size() - 1; i++) for (int j = i + 1; j < tasks.size(); j++) {
                String idxName1 = ModelUtils.taskNameFormat(
                        tasks.get(i).getLotId(),
                        tasks.get(i).getStepAbsSeq()
                    ),
                    idxName2 = ModelUtils.taskNameFormat(
                        tasks.get(j).getLotId(),
                        tasks.get(j).getStepAbsSeq()
                    );
                String varName = ModelUtils.varNameFormat(
                    List.of(idxName1, machine.getEqpId(), idxName2, machine.getEqpId())
                );
                hintPrecedence.put(varName, 1);
            }
        }
        return hintPrecedence;
    }

    public static List<String> getChunkLotList(
        List<List<Lot>> levelLots,
        int curLevel,
        ObjectLoader objectLoader
    ) {
        if (curLevel == 0) {
            List<String> lotList = new ArrayList<>();
            for (Lot lot : levelLots.get(0)) lotList.add(lot.getLotId());
            levelLots.set(0, new ArrayList<>());
            return lotList;
        }
        if ((curLevel >= 1 && curLevel <= 6) || (curLevel >= 11 && curLevel <= 15)) {
            int size = ModelConfig.CHUNK_SIZE[curLevel];
            return getChunkLotsByLevel(levelLots, curLevel, size, objectLoader);
        }
        if (curLevel >= 7 && curLevel <= 10) {
            int size = ModelConfig.CHUNK_SIZE[curLevel];
            pullCount += 1;
            if (pullCount % 2 == 1) {
                List<String> lowWipEqps = objectLoader.getLowWipEqps();
                if (!lowWipEqps.isEmpty()) {
                    List<String> lotList = objectLoader.getPullLotForEqps(lowWipEqps, levelLots, size);
                    if (!lotList.isEmpty()) return lotList;
                }
            }
            return getChunkLotsByLevel(levelLots, curLevel, size, objectLoader);
        }
        return new ArrayList<>();
    }

    private static List<String> getChunkLotsByLevel(
        List<List<Lot>> levelLots,
        int levelId,
        int lotSize,
        ObjectLoader objectLoader
    ) {
        List<Lot> remainLots = new ArrayList<>(levelLots.get(levelId)),
            resLots = new ArrayList<>();
        int end = Math.min(lotSize, remainLots.size());
        resLots.addAll(remainLots.subList(0, end));
        List<Lot> remaining = new ArrayList<>(remainLots.subList(end, remainLots.size()));
        for (Lot lot : new ArrayList<>(resLots)) {
            ObjectLoader.Pair<List<Lot>, List<Lot>> foupRes = objectLoader.getLotSameFoup(
                remaining,
                lot.getFoupId()
            );
            remaining = foupRes.getKey();
            resLots.addAll(foupRes.getValue());
        }
        List<String> lotIdList = new ArrayList<>();
        for (Lot lot : resLots) lotIdList.add(lot.getLotId());
        levelLots.set(levelId, remaining);
        return lotIdList;
    }

    public static void mainScheduler(DataInterfaceStruct dataItf) {
        long st = System.nanoTime();
        try {
            ObjectLoader objLoader = new ObjectLoader(dataItf.productLineData, dataItf.planAhead);
            List<List<Lot>> levelLots = buildLotInternalLevel(objLoader);
            levelLots = reorderingLotsInLevel(levelLots);
            Map<String, Step> preTasks = nullSignal(),
                orgTasks = new LinkedHashMap<>();
            for (Integer level : objLoader.levelTable) {
                double solveTimeLimit =
                    level <= 6 ? ModelConfig.TIME_LIMITS : ModelConfig.LOW_PRIORITY_TIME_LIMIT;
                int count = 0;
                while (true) {
                    if ((System.nanoTime() - st) / 1e9 > ModelConfig.TOTAL_TIME_LIMITS) {
                        log.info("level: {} chunk {} out of solve time limit, skip", level, count);
                        break;
                    }
                    List<String> lotList = getChunkLotList(levelLots, level, objLoader);
                    if (lotList.isEmpty()) break;
                    Set<String> lotSet = new LinkedHashSet<>(lotList);
                    log.info("Start level: {} chunk {}, lot list len {}", level, count, lotList.size());
                    ModelPreprocess preprocessModel = new ModelPreprocess(
                        objLoader,
                        solveTimeLimit,
                        lotSet,
                        preTasks
                    );
                    preprocessModel.run();
                    QtCheckEngine qtModel = new QtCheckEngine(
                        objLoader,
                        solveTimeLimit,
                        lotSet,
                        preTasks,
                        level != 0
                    );
                    boolean isSolvedQt = qtModel.run();
                    LotSchedulerEngine lotModel = new LotSchedulerEngine(
                        objLoader,
                        solveTimeLimit,
                        lotSet,
                        preTasks
                    );
                    boolean isSolvedLot = lotModel.run();
                    count += 1;
                    if (!isSolvedLot || !isSolvedQt) continue;
                    for (var taskEntry : lotModel.indexer.tasks.entrySet())
                        if (lotSet.contains(taskEntry.getValue().getLotId())) orgTasks.put(
                            taskEntry.getKey(),
                            taskEntry.getValue()
                        );
                    preTasks = unionTasks(objLoader);
                    log.info("org tasks size: {}", lotModel.indexer.tasks.size());
                    log.info("union whole tasks: {}", preTasks.size());
                }
            }
            ResultsToDf resultsHelper = new ResultsToDf(objLoader, orgTasks);
            List<Map<String, Object>> eqpEventDf = resultsHelper.schedulerRecordDetail(false);
            log.info("模型结果eqp_event_df规模为{}", eqpEventDf.size());
            dataItf.setAlgResultDf(eqpEventDf);
            dataItf.setAlgUnschedulerReasonInfo(objLoader.unschedulerReason);
        } catch (Exception e) {
            dataItf.updateStatus(DataInterfaceStruct.STATUS_FAILED, "排程执行失败");
            log.error("排程执行失败", e);
        }
    }

    private static Map<String, Step> nullSignal() {
        return null;
    }

    private static final class LotPos {

        int originalLvl, originalIdx;
        String lotId;
        boolean isValid, isSmall, isLarge;
        List<String> scannerList;
        boolean isTraversed;

        LotPos(
            int originalLvl,
            int originalIdx,
            String lotId,
            boolean isValid,
            boolean isSmall,
            boolean isLarge,
            List<String> scannerList,
            boolean isTraversed
        ) {
            this.originalLvl = originalLvl;
            this.originalIdx = originalIdx;
            this.lotId = lotId;
            this.isValid = isValid;
            this.isSmall = isSmall;
            this.isLarge = isLarge;
            this.scannerList = scannerList;
            this.isTraversed = isTraversed;
        }
    }
}
