package com.hermeticsealing.tf2relay;

record RelayState(
    String logFileKey,
    long offset,
    String lastPublishedRecordId,
    String lastPublishedLineSha256
) {
    static RelayState empty() {
        return new RelayState("", 0L, "", "");
    }
}
