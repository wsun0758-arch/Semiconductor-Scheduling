package com.pxsemi.fso.algorithm.scheduling.stackingbond.port;

/**
 * (lot, group) 索引键
 *
 * @param lotId   Lot ID
 * @param groupId Stacking Bond Group ID
 */
public record StackingBondGroupKey(String lotId, String groupId) {
}
