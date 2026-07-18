package com.hermeticsealing.tf2relay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class JsonRecordParser {
    private final ObjectMapper objectMapper = new ObjectMapper();

    JsonLineRecord parse(long startOffset, long nextOffset, String line) throws Exception {
        JsonNode root = objectMapper.readTree(line);
        String recordId = text(root, "id");
        String recordType = text(root, "type");
        return new JsonLineRecord(startOffset, nextOffset, line, recordId, recordType, sha256(line));
    }

    private static String text(JsonNode root, String fieldName) {
        JsonNode value = root.get(fieldName);
        return value != null && value.isTextual() ? value.asText() : "";
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
