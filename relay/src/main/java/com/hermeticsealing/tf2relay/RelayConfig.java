package com.hermeticsealing.tf2relay;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

final class RelayConfig {
    private static final Pattern SOURCE_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");

    final List<LogSource> logSources;
    final Path stateFile;
    final int recentEntryScanLimit;
    final boolean catchUpRecentEntriesOnFirstRun;
    final int queueCapacity;
    final Duration pollInterval;
    final Duration reconnectDelay;

    final String brokerHost;
    final int brokerPort;
    final String brokerUsername;
    final String brokerPassword;
    final String brokerVirtualHost;

    final boolean declareTopology;
    final String exchange;
    final String exchangeType;
    final boolean exchangeDurable;
    final String queue;
    final boolean queueDurable;
    final String routingKey;
    final Duration publishConfirmTimeout;

    final List<CommandTarget> commandTargets;
    final long commandFileMaxBytes;
    final int commandMaxLineBytes;
    final Duration commandMaxTtl;
    final boolean commandDeclareTopology;
    final String commandExchange;
    final String commandExchangeType;
    final boolean commandExchangeDurable;
    final String commandQueue;
    final boolean commandQueueDurable;
    final String commandRoutingKey;

    private RelayConfig(Properties properties, Path configPath) {
        Path baseDir = configPath.toAbsolutePath().getParent();

        logSources = parseLogSources(properties, baseDir);
        stateFile = resolvePath(baseDir, properties.getProperty("state.file", "tf2-event-relay.state"));
        recentEntryScanLimit = integer(properties, "startup.recentEntryScanLimit", 10);
        catchUpRecentEntriesOnFirstRun = bool(properties, "startup.catchUpRecentEntriesOnFirstRun", true);
        queueCapacity = integer(properties, "relay.queueCapacity", 1000);
        pollInterval = millis(properties, "relay.pollIntervalMs", 1000);
        reconnectDelay = millis(properties, "relay.reconnectDelayMs", 5000);

        brokerHost = properties.getProperty("rabbitmq.host", "localhost");
        brokerPort = integer(properties, "rabbitmq.port", 5672);
        brokerUsername = properties.getProperty("rabbitmq.username", "guest");
        brokerPassword = properties.getProperty("rabbitmq.password", "guest");
        brokerVirtualHost = properties.getProperty("rabbitmq.virtualHost", "/");

        declareTopology = bool(properties, "rabbitmq.declareTopology", true);
        exchange = properties.getProperty("rabbitmq.exchange", "tf2.events");
        exchangeType = properties.getProperty("rabbitmq.exchangeType", "topic");
        exchangeDurable = bool(properties, "rabbitmq.exchangeDurable", true);
        queue = properties.getProperty("rabbitmq.queue", "tf2.events");
        queueDurable = bool(properties, "rabbitmq.queueDurable", true);
        routingKey = properties.getProperty("rabbitmq.routingKey", "tf2.events");
        publishConfirmTimeout = millis(properties, "rabbitmq.publishConfirmTimeoutMs", 5000);

        commandTargets = parseCommandTargets(properties, baseDir);
        commandFileMaxBytes = longInteger(properties, "command.fileMaxBytes", 1_048_576L);
        commandMaxLineBytes = integer(properties, "command.maxLineBytes", 1024);
        commandMaxTtl = seconds(properties, "command.maxTtlSeconds", 300);
        commandDeclareTopology = bool(properties, "rabbitmq.command.declareTopology", true);
        commandExchange = properties.getProperty("rabbitmq.command.exchange", "tf2.commands");
        commandExchangeType = properties.getProperty("rabbitmq.command.exchangeType", "topic");
        commandExchangeDurable = bool(properties, "rabbitmq.command.exchangeDurable", true);
        commandQueue = commandTargets.isEmpty() ? "" : required(properties, "rabbitmq.command.queue");
        commandQueueDurable = bool(properties, "rabbitmq.command.queueDurable", true);
        commandRoutingKey = commandTargets.isEmpty() ? "" : required(properties, "rabbitmq.command.routingKey");

        if (commandFileMaxBytes <= 0) {
            throw new IllegalArgumentException("command.fileMaxBytes must be greater than zero");
        }
        if (commandMaxLineBytes < 128
            || commandMaxLineBytes > 1024
            || commandMaxLineBytes > commandFileMaxBytes) {
            throw new IllegalArgumentException(
                "command.maxLineBytes must be 128-1024 and no greater than command.fileMaxBytes"
            );
        }
        if (commandMaxTtl.isZero() || commandMaxTtl.isNegative()) {
            throw new IllegalArgumentException("command.maxTtlSeconds must be greater than zero");
        }
    }

    private static List<LogSource> parseLogSources(Properties properties, Path baseDir) {
        String configuredSources = required(properties, "log.sources");
        List<LogSource> sources = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (String item : configuredSources.split(",", -1)) {
            String sourceId = item.trim();
            if (sourceId.isEmpty()) {
                throw new IllegalArgumentException("log.sources contains an empty source identifier");
            }
            if (!SOURCE_ID_PATTERN.matcher(sourceId).matches()) {
                throw new IllegalArgumentException(
                    "Invalid log source identifier '" + sourceId + "'; use only letters, digits, underscore, and hyphen"
                );
            }
            if (!seen.add(sourceId)) {
                throw new IllegalArgumentException("Duplicate log source identifier: " + sourceId);
            }

            Path file = resolvePath(baseDir, required(properties, "log." + sourceId + ".file"));
            sources.add(new LogSource(sourceId, file));
        }

        return List.copyOf(sources);
    }

    private static List<CommandTarget> parseCommandTargets(Properties properties, Path baseDir) {
        String configuredTargets = properties.getProperty("command.targets", "").trim();
        if (configuredTargets.isEmpty()) {
            return List.of();
        }

        List<CommandTarget> targets = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<Path> seenFiles = new HashSet<>();

        for (String item : configuredTargets.split(",", -1)) {
            String targetId = item.trim();
            if (targetId.isEmpty()) {
                throw new IllegalArgumentException("command.targets contains an empty target identifier");
            }
            if (targetId.length() > 128 || !SOURCE_ID_PATTERN.matcher(targetId).matches()) {
                throw new IllegalArgumentException(
                    "Invalid command target identifier '" + targetId
                        + "'; use 1-128 letters, digits, underscores, or hyphens"
                );
            }
            if (!seen.add(targetId)) {
                throw new IllegalArgumentException("Duplicate command target identifier: " + targetId);
            }

            Path file = resolvePath(baseDir, required(properties, "command." + targetId + ".file"));
            if (!seenFiles.add(file.toAbsolutePath().normalize())) {
                throw new IllegalArgumentException("Duplicate command target file: " + file);
            }
            targets.add(new CommandTarget(targetId, file));
        }

        return List.copyOf(targets);
    }

    static RelayConfig load(Path configPath) throws IOException {
        Properties properties = new Properties();
        try (InputStream input = java.nio.file.Files.newInputStream(configPath)) {
            properties.load(input);
        }
        return new RelayConfig(properties, configPath);
    }

    private static String required(Properties properties, String name) {
        String value = properties.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required config property: " + name);
        }
        return value.trim();
    }

    private static Path resolvePath(Path baseDir, String value) {
        Path path = Path.of(value.trim());
        if (path.isAbsolute()) {
            return path.normalize();
        }
        return baseDir.resolve(path).normalize();
    }

    private static int integer(Properties properties, String name, int defaultValue) {
        String value = properties.getProperty(name);
        return value == null || value.isBlank() ? defaultValue : Integer.parseInt(value.trim());
    }

    private static long longInteger(Properties properties, String name, long defaultValue) {
        String value = properties.getProperty(name);
        return value == null || value.isBlank() ? defaultValue : Long.parseLong(value.trim());
    }

    private static boolean bool(Properties properties, String name, boolean defaultValue) {
        String value = properties.getProperty(name);
        return value == null || value.isBlank() ? defaultValue : Boolean.parseBoolean(value.trim());
    }

    private static Duration millis(Properties properties, String name, long defaultValue) {
        String value = properties.getProperty(name);
        return Duration.ofMillis(value == null || value.isBlank() ? defaultValue : Long.parseLong(value.trim()));
    }

    private static Duration seconds(Properties properties, String name, long defaultValue) {
        String value = properties.getProperty(name);
        return Duration.ofSeconds(value == null || value.isBlank() ? defaultValue : Long.parseLong(value.trim()));
    }
}
