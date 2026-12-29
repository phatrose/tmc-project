package vn.tmc.edge.gatestation.infrastructure;

import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

/**
 * PHỤ TRÁCH: Task 2. JSON của API Edge theo CONTRACT-V1.md §2: UTF-8, camelCase, enum UPPER_SNAKE_CASE,
 * Instant là UTC ISO 8601 đúng 3 chữ số mili giây (ví dụ 2026-11-17T02:00:00.000Z), field null vẫn xuất hiện.
 * Request nghiêm ngặt: field lạ bị từ chối, key trùng bị từ chối, không có token thừa sau JSON, không ép kiểu ngầm.
 */
final class ScanWireJson {
    private static final DateTimeFormatter INSTANT_FORMAT = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(tools.jackson.databind.cfg.EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .addModule(new SimpleModule().addSerializer(Instant.class, new ValueSerializer<>() {
                @Override
                public void serialize(Instant value, JsonGenerator generator, SerializationContext provider) {
                    generator.writeString(INSTANT_FORMAT.format(value));
                }
            }))
            .build();

    private ScanWireJson() {}
}
