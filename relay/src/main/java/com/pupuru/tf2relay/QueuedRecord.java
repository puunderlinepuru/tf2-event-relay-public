package com.pupuru.tf2relay;

record QueuedRecord(
    LogSource source,
    JsonLineRecord record
) {
}
