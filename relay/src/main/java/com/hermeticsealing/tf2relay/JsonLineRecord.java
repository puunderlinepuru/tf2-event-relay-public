package com.hermeticsealing.tf2relay;

record JsonLineRecord(
    long startOffset,
    long nextOffset,
    String line,
    String recordId,
    String recordType,
    String sha256
) {
}
