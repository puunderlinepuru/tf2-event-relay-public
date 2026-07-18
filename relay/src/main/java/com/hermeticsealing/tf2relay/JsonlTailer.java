package com.hermeticsealing.tf2relay;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

final class JsonlTailer implements Runnable {
    private static final Logger LOG = Logger.getLogger(JsonlTailer.class.getName());

    private final LogSource source;
    private final Duration pollInterval;
    private final JsonRecordParser parser;
    private final BlockingQueue<QueuedRecord> queue;
    private final AtomicBoolean running;
    private long readOffset;

    JsonlTailer(
        LogSource source,
        long startOffset,
        Duration pollInterval,
        JsonRecordParser parser,
        BlockingQueue<QueuedRecord> queue,
        AtomicBoolean running
    ) {
        this.source = source;
        this.readOffset = startOffset;
        this.pollInterval = pollInterval;
        this.parser = parser;
        this.queue = queue;
        this.running = running;
    }

    @Override
    public void run() {
        LOG.info(() -> "Tailing source " + source.id() + " at " + source.file() + " from offset " + readOffset);

        while (running.get()) {
            try {
                if (!Files.exists(source.file())) {
                    sleep();
                    continue;
                }

                long size = Files.size(source.file());
                if (size < readOffset) {
                    LOG.warning(() -> "Log source " + source.id()
                        + " is smaller than its read offset. Assuming truncation and restarting at 0.");
                    readOffset = 0L;
                }

                boolean readAny = readAvailableCompleteLines();
                if (!readAny) {
                    sleep();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Tailer error; will retry", e);
                try {
                    sleep();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private boolean readAvailableCompleteLines() throws Exception {
        boolean readAny = false;

        try (RandomAccessFile file = new RandomAccessFile(source.file().toFile(), "r")) {
            file.seek(readOffset);

            while (running.get()) {
                long lineStart = readOffset;
                byte[] bytes = readLineBytes(file);
                if (bytes == null) {
                    break;
                }

                long nextOffset = file.getFilePointer();
                readOffset = nextOffset;
                String line = new String(bytes, StandardCharsets.UTF_8);
                if (line.isBlank()) {
                    continue;
                }

                JsonLineRecord record = parser.parse(lineStart, nextOffset, line);
                queue.put(new QueuedRecord(source, record));
                readAny = true;
            }
        }

        return readAny;
    }

    private static byte[] readLineBytes(RandomAccessFile file) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();

        while (true) {
            int value = file.read();
            if (value < 0) {
                return null;
            }
            if (value == '\n') {
                return out.toByteArray();
            }
            if (value != '\r') {
                out.write(value);
            }
        }
    }

    private void sleep() throws InterruptedException {
        Thread.sleep(pollInterval.toMillis());
    }
}
