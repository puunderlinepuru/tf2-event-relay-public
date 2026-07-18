package com.hermeticsealing.tf2relay;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

final class RecentLogScanner {
    private final JsonRecordParser parser;

    RecentLogScanner(JsonRecordParser parser) {
        this.parser = parser;
    }

    List<JsonLineRecord> readRecentCompleteRecords(Path logFile, int limit) throws IOException {
        if (!Files.exists(logFile) || limit <= 0) {
            return List.of();
        }

        ArrayDeque<LineSlice> slices = new ArrayDeque<>();
        try (RandomAccessFile file = new RandomAccessFile(logFile.toFile(), "r")) {
            long completeEnd = file.length();
            if (completeEnd == 0L) {
                return List.of();
            }

            long pos = completeEnd - 1;
            if (readByte(file, pos) != '\n') {
                while (pos >= 0 && readByte(file, pos) != '\n') {
                    pos--;
                }
                completeEnd = pos + 1;
            }

            if (completeEnd == 0L) {
                return List.of();
            }

            long contentEnd = completeEnd;
            if (readByte(file, completeEnd - 1) == '\n') {
                contentEnd = completeEnd - 1;
            }

            long nextOffset = completeEnd;
            pos = contentEnd - 1;
            while (pos >= 0 && slices.size() < limit) {
                if (readByte(file, pos) == '\n') {
                    long lineStart = pos + 1;
                    if (contentEnd > lineStart) {
                        slices.addFirst(new LineSlice(lineStart, contentEnd, nextOffset));
                    }
                    nextOffset = pos + 1;
                    contentEnd = pos;
                }
                pos--;
            }

            if (slices.size() < limit && contentEnd > 0) {
                slices.addFirst(new LineSlice(0, contentEnd, nextOffset));
            }

            List<JsonLineRecord> records = new ArrayList<>();
            for (LineSlice slice : slices) {
                long length = slice.contentEndExclusive - slice.start;
                if (length <= 0L || length > Integer.MAX_VALUE) {
                    continue;
                }

                byte[] bytes = new byte[(int) length];
                file.seek(slice.start);
                file.readFully(bytes);
                String line = new String(bytes, StandardCharsets.UTF_8).stripTrailing();
                if (!line.isBlank()) {
                    try {
                        records.add(parser.parse(slice.start, slice.nextOffset, line));
                    } catch (Exception ignored) {
                        // A malformed old line should not prevent the relay from tailing new valid records.
                    }
                }
            }
            return records;
        }
    }

    private static int readByte(RandomAccessFile file, long pos) throws IOException {
        file.seek(pos);
        return file.read();
    }

    private record LineSlice(long start, long contentEndExclusive, long nextOffset) {
    }
}
