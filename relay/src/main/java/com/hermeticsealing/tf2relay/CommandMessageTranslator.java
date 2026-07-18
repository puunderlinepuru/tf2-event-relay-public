package com.hermeticsealing.tf2relay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.regex.Pattern;

final class CommandMessageTranslator {
    private static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern RECIPIENT_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final String RECORD_TYPE = "tf2_server_command";
    private static final String PRINT_TO_CHAT_ALL_COMMAND = "PrintToChatAll";
    private static final String PRINT_CENTER_TEXT_ALL_COMMAND = "PrintCenterTextAll";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final int maxLineBytes;
    private final long maxTtlSeconds;

    CommandMessageTranslator(int maxLineBytes, long maxTtlSeconds) {
        this.maxLineBytes = maxLineBytes;
        this.maxTtlSeconds = maxTtlSeconds;
    }

    TranslatedCommand translate(byte[] body) throws InvalidCommandException {
        final JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (Exception e) {
            throw new InvalidCommandException("message body is not valid JSON", e);
        }

        if (root == null || !root.isObject()) {
            throw new InvalidCommandException("message body must be a JSON object");
        }
        if (!RECORD_TYPE.equals(text(root, "type"))) {
            throw new InvalidCommandException("type must be " + RECORD_TYPE);
        }
        if (!root.path("version").isIntegralNumber()
            || !root.path("version").canConvertToInt()
            || root.path("version").intValue() != 1) {
            throw new InvalidCommandException("version must be the integer 1");
        }

        String id = text(root, "id");
        if (!ID_PATTERN.matcher(id).matches()) {
            throw new InvalidCommandException("id must be 1-128 safe ASCII identifier characters");
        }

        String recipient = text(root, "recipient");
        if (!RECIPIENT_PATTERN.matcher(recipient).matches()) {
            throw new InvalidCommandException(
                "recipient must be 1-128 ASCII letters, digits, underscores, or hyphens"
            );
        }

        JsonNode expiresAtNode = root.path("expires_at");
        if (!expiresAtNode.isIntegralNumber() || !expiresAtNode.canConvertToLong()) {
            throw new InvalidCommandException("expires_at must be an integer Unix timestamp");
        }
        long expiresAt = expiresAtNode.longValue();
        long now = Instant.now().getEpochSecond();
        if (expiresAt <= now) {
            throw new InvalidCommandException("command has expired");
        }
        if (expiresAt - now > maxTtlSeconds) {
            throw new InvalidCommandException("command expiry exceeds command.maxTtlSeconds");
        }
        if (expiresAt > Integer.MAX_VALUE) {
            throw new InvalidCommandException("expires_at exceeds the SourcePawn timestamp range");
        }

        String command = text(root, "command");
        if (!PRINT_TO_CHAT_ALL_COMMAND.equals(command)
            && !PRINT_CENTER_TEXT_ALL_COMMAND.equals(command)) {
            throw new InvalidCommandException("unsupported command: " + command);
        }

        String payload = text(root, "payload");
        if (payload.isBlank()) {
            throw new InvalidCommandException("command payload must not be blank");
        }

        String line = "1\t" + id + "\t" + expiresAt + "\t" + command + "\t" + escape(payload) + "\n";
        if (line.getBytes(StandardCharsets.UTF_8).length > maxLineBytes) {
            throw new InvalidCommandException("translated command exceeds command.maxLineBytes");
        }
        return new TranslatedCommand(recipient, id, line);
    }

    private static String text(JsonNode root, String field) throws InvalidCommandException {
        JsonNode value = root.path(field);
        if (!value.isTextual()) {
            throw new InvalidCommandException(field + " must be a string");
        }
        return value.textValue();
    }

    private static String escape(String value) throws InvalidCommandException {
        StringBuilder escaped = new StringBuilder(value.length());
        for (int offset = 0; offset < value.length();) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);

            switch (codePoint) {
                case '\\' -> escaped.append("\\\\");
                case '\t' -> escaped.append("\\t");
                case '\r' -> escaped.append("\\r");
                case '\n' -> escaped.append("\\n");
                default -> {
                    if (Character.isISOControl(codePoint)) {
                        throw new InvalidCommandException("message contains an unsupported control character");
                    }
                    escaped.appendCodePoint(codePoint);
                }
            }
        }
        return escaped.toString();
    }

    static final class InvalidCommandException extends Exception {
        InvalidCommandException(String message) {
            super(message);
        }

        InvalidCommandException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
