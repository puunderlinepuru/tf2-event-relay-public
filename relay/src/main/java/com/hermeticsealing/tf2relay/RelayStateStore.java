package com.hermeticsealing.tf2relay;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

final class RelayStateStore {
    private final Path stateFile;

    RelayStateStore(Path stateFile) {
        this.stateFile = stateFile;
    }

    Map<String, RelayState> load(Iterable<LogSource> sources) throws IOException {
        List<LogSource> configuredSources = new ArrayList<>();
        sources.forEach(configuredSources::add);
        Map<String, RelayState> states = new HashMap<>();
        if (!Files.exists(stateFile)) {
            return states;
        }

        Properties properties = new Properties();
        try (var input = Files.newInputStream(stateFile)) {
            properties.load(input);
        }

        for (LogSource source : configuredSources) {
            String prefix = "source." + source.id() + ".";
            String logFileKey = properties.getProperty(prefix + "logFileKey", "");
            if (logFileKey.isBlank()) {
                continue;
            }
            states.put(source.id(), new RelayState(
                logFileKey,
                Long.parseLong(properties.getProperty(prefix + "offset", "0")),
                properties.getProperty(prefix + "lastPublishedRecordId", ""),
                properties.getProperty(prefix + "lastPublishedLineSha256", "")
            ));
        }

        if (states.isEmpty()
            && configuredSources.size() == 1
            && !properties.getProperty("logFileKey", "").isBlank()) {
            LogSource source = configuredSources.get(0);
            states.put(source.id(), new RelayState(
                properties.getProperty("logFileKey"),
                Long.parseLong(properties.getProperty("offset", "0")),
                properties.getProperty("lastPublishedRecordId", ""),
                properties.getProperty("lastPublishedLineSha256", "")
            ));
        }
        return states;
    }

    void save(Map<String, RelayState> states) throws IOException {
        Files.createDirectories(stateFile.toAbsolutePath().getParent());

        Properties properties = new Properties();
        for (Map.Entry<String, RelayState> entry : states.entrySet()) {
            String prefix = "source." + entry.getKey() + ".";
            RelayState state = entry.getValue();
            properties.setProperty(prefix + "logFileKey", state.logFileKey());
            properties.setProperty(prefix + "offset", Long.toString(state.offset()));
            properties.setProperty(prefix + "lastPublishedRecordId", state.lastPublishedRecordId());
            properties.setProperty(prefix + "lastPublishedLineSha256", state.lastPublishedLineSha256());
        }
        properties.setProperty("updatedAt", OffsetDateTime.now().toString());

        Path temp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
        try (OutputStream output = Files.newOutputStream(temp)) {
            properties.store(output, "TF2 event relay state. Updated only after RabbitMQ publish confirms.");
        }
        Files.move(temp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
