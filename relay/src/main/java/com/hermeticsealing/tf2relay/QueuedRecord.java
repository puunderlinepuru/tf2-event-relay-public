package com.hermeticsealing.tf2relay;

record QueuedRecord(
    LogSource source,
    JsonLineRecord record
) {
}
