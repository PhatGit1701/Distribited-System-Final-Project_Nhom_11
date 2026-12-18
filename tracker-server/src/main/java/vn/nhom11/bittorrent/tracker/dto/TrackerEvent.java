package vn.nhom11.bittorrent.tracker.dto;

import java.time.Instant;

/** Immutable control-plane audit event emitted by the Central Tracker. */
public record TrackerEvent(long sequence, Instant timestamp, String type,
                           String fileId, String peerId, String message) {}
