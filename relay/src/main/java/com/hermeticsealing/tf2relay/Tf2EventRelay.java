package com.hermeticsealing.tf2relay;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class Tf2EventRelay {
    private static final Logger LOG = Logger.getLogger(Tf2EventRelay.class.getName());

    private Tf2EventRelay() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("Usage: java -jar tf2-event-relay.jar /path/to/tf2-event-relay.properties");
            System.exit(2);
        }

        RelayConfig config = RelayConfig.load(Path.of(args[0]));
        JsonRecordParser parser = new JsonRecordParser();
        RelayStateStore stateStore = new RelayStateStore(config.stateFile);
        Map<String, RelayState> states = stateStore.load(config.logSources);
        Map<String, Long> startOffsets = new HashMap<>();
        for (LogSource source : config.logSources) {
            RelayState state = states.getOrDefault(source.id(), RelayState.empty());
            startOffsets.put(source.id(), chooseStartOffset(config, parser, source, state, fileKey(source.file())));
        }

        BlockingQueue<QueuedRecord> queue = new ArrayBlockingQueue<>(config.queueCapacity);
        AtomicBoolean running = new AtomicBoolean(true);
        Thread commandConsumer = config.commandTargets.isEmpty()
            ? null
            : new Thread(new RabbitCommandConsumer(config, running), "rabbit-command-consumer");
        AtomicInteger tailerNumber = new AtomicInteger();
        ExecutorService tailers = Executors.newFixedThreadPool(config.logSources.size(), runnable -> {
            Thread thread = new Thread(runnable, "jsonl-tailer-" + tailerNumber.incrementAndGet());
            thread.setDaemon(false);
            return thread;
        });

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LOG.info("Shutdown requested.");
            running.set(false);
            tailers.shutdownNow();
            if (commandConsumer != null) {
                commandConsumer.interrupt();
            }
        }, "shutdown"));

        if (commandConsumer != null) {
            commandConsumer.setDaemon(false);
            commandConsumer.start();
        }

        for (LogSource source : config.logSources) {
            tailers.submit(new JsonlTailer(
                source,
                startOffsets.get(source.id()),
                config.pollInterval,
                parser,
                queue,
                running
            ));
        }

        try (RabbitPublisher publisher = new RabbitPublisher(config)) {
            while (running.get()) {
                QueuedRecord queuedRecord = queue.poll(1, TimeUnit.SECONDS);
                if (queuedRecord == null) {
                    continue;
                }
                if (!publishWithRetry(config, publisher, queuedRecord.record(), running)) {
                    break;
                }
                JsonLineRecord record = queuedRecord.record();
                LogSource source = queuedRecord.source();
                states.put(source.id(), new RelayState(
                    fileKey(source.file()),
                    record.nextOffset(),
                    record.recordId(),
                    record.sha256()
                ));
                stateStore.save(states);
                LOG.info(() -> "Published source=" + source.id()
                    + " offset=" + record.startOffset()
                    + " nextOffset=" + record.nextOffset()
                    + " record_id=" + printable(record.recordId()));
            }
        } finally {
            running.set(false);
            tailers.shutdownNow();
            if (commandConsumer != null) {
                commandConsumer.interrupt();
            }
            if (!tailers.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warning("One or more log tailers did not stop within five seconds.");
            }
            if (commandConsumer != null) {
                commandConsumer.join(5000);
                if (commandConsumer.isAlive()) {
                    LOG.warning("Command consumer did not stop within five seconds.");
                }
            }
        }
    }

    private static boolean publishWithRetry(
        RelayConfig config,
        RabbitPublisher publisher,
        JsonLineRecord record,
        AtomicBoolean running
    ) throws InterruptedException {
        while (running.get()) {
            try {
                publisher.publish(record);
                return true;
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Publish failed; will retry without advancing offset", e);
                try {
                    publisher.close();
                } catch (Exception ignored) {
                }
                Thread.sleep(config.reconnectDelay.toMillis());
            }
        }
        return false;
    }

    private static long chooseStartOffset(
        RelayConfig config,
        JsonRecordParser parser,
        LogSource source,
        RelayState state,
        String currentLogFileKey
    ) throws Exception {
        long logSize = Files.exists(source.file()) ? Files.size(source.file()) : 0L;

        if (!state.logFileKey().isBlank()
            && state.logFileKey().equals(currentLogFileKey)
            && state.offset() >= 0
            && state.offset() <= logSize) {
            LOG.info(() -> "Using saved state offset " + state.offset() + " for source " + source.id());
            return state.offset();
        }

        RecentLogScanner scanner = new RecentLogScanner(parser);
        List<JsonLineRecord> recentRecords = scanner.readRecentCompleteRecords(source.file(), config.recentEntryScanLimit);

        if (!state.lastPublishedRecordId().isBlank()) {
            for (int i = recentRecords.size() - 1; i >= 0; i--) {
                JsonLineRecord record = recentRecords.get(i);
                if (state.lastPublishedRecordId().equals(record.recordId())) {
                    LOG.info(() -> "Recovered source " + source.id() + " offset from recent record_id "
                        + state.lastPublishedRecordId());
                    return record.nextOffset();
                }
            }
        }

        if (!state.lastPublishedLineSha256().isBlank()) {
            for (int i = recentRecords.size() - 1; i >= 0; i--) {
                JsonLineRecord record = recentRecords.get(i);
                if (state.lastPublishedLineSha256().equals(record.sha256())) {
                    LOG.info(() -> "Recovered source " + source.id() + " offset from recent line checksum.");
                    return record.nextOffset();
                }
            }
        }

        if (state.logFileKey().isBlank() && config.catchUpRecentEntriesOnFirstRun && !recentRecords.isEmpty()) {
            long firstRecentOffset = recentRecords.get(0).startOffset();
            LOG.info(() -> "No state found for source " + source.id()
                + ". Catching up from first of recent records at offset " + firstRecentOffset);
            return firstRecentOffset;
        }

        LOG.warning("Could not match saved state for source " + source.id() + ". Starting at end of file.");
        return logSize;
    }

    private static String fileKey(Path path) throws Exception {
        if (!Files.exists(path)) {
            return path.toAbsolutePath().normalize().toString();
        }
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
        Object key = attributes.fileKey();
        return path.toAbsolutePath().normalize() + "|" + (key == null ? attributes.creationTime() : key.toString());
    }

    private static String printable(String value) {
        return value == null || value.isBlank() ? "(none)" : value;
    }
}
