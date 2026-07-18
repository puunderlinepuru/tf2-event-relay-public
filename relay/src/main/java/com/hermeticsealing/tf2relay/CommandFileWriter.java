package com.hermeticsealing.tf2relay;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.logging.Logger;

final class CommandFileWriter {
    private static final Logger LOG = Logger.getLogger(CommandFileWriter.class.getName());

    private final Path path;
    private final long maxBytes;

    CommandFileWriter(Path path, long maxBytes) throws IOException {
        this.path = path;
        this.maxBytes = maxBytes;

        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if (!Files.exists(path)) {
            Files.createFile(path);
        }
        LOG.info(() -> "Command file: " + path.toAbsolutePath().normalize());
    }

    synchronized void append(String line) throws IOException {
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        long currentSize = Files.size(path);
        boolean truncate = currentSize + bytes.length > maxBytes;

        StandardOpenOption[] options = truncate
            ? new StandardOpenOption[] { StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING }
            : new StandardOpenOption[] { StandardOpenOption.WRITE, StandardOpenOption.APPEND };

        if (truncate) {
            LOG.warning(() -> "Command file reached its configured maximum; truncating before the next command: " + path);
        }

        try (FileChannel channel = FileChannel.open(path, options)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(false);
        }
    }
}
