package cn.knowledgeharness.infrastructure.knowledge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

record KnowledgeJson(ObjectMapper mapper) {
    String write(Object value) {
        try {
            return value == null ? null : mapper.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Could not encode knowledge metadata.", failure);
        }
    }

    <T> T read(String value, TypeReference<T> type) {
        try {
            return value == null ? null : mapper.readValue(value, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Could not decode knowledge metadata.", failure);
        }
    }
}
