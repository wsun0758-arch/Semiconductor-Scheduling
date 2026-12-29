package com.pxsemi.fso.algorithm.scheduling.stackingbond.port;

/**
 * (lot, free layer) 索引键
 *
 * @param lotId   Lot ID
 * @param layerId Free Layer ID
 */
public record StackingBondFreeLayerKey(String lotId, String layerId) {
}
