package com.shivam.doctordesk.common;

import org.springframework.stereotype.Component;
// Spring Boot 4 (Jackson 3):
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
// For Spring Boot 3 (Jackson 2), replace the import above with:
// import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The single JSON integration point. Jackson 2 and 3 differ only in the import used here.
 */
@Component
public class JsonSupport {

    private final ObjectMapper mapper;

    public JsonSupport(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialize failed", e);
        }
    }

    public <T> T fromJson(String json, Class<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON parse failed", e);
        }
    }

    /** Parses stored JSON into a generic type (e.g. clinic services/FAQ, issue #38). */
    public <T> T fromJson(String json, TypeReference<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON parse failed", e);
        }
    }

    /** Parses stored JSON for field extraction (e.g. outbound payloads, issue #37). */
    public JsonNode readTree(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON parse failed", e);
        }
    }
}
