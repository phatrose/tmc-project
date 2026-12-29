package vn.tmc.edge.edgesync.infrastructure;

import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;
import tools.jackson.databind.module.SimpleModule;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;

final class WireJson {
    private static final DateTimeFormatter INSTANT_FORMAT = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(tools.jackson.databind.cfg.EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .addModule(new SimpleModule().addSerializer(Instant.class, new ValueSerializer<>() {
                @Override
                public void serialize(Instant value, JsonGenerator generator, SerializationContext provider) {
                    generator.writeString(INSTANT_FORMAT.format(value));
                }
            }).addDeserializer(Instant.class, new ValueDeserializer<>() {
                @Override
                public Instant deserialize(JsonParser parser, DeserializationContext context) {
                    if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                        return context.reportInputMismatch(Instant.class, "Expected a UTC millisecond timestamp");
                    }
                    String text = parser.getText();
                    try {
                        var instant = Instant.parse(text);
                        if (INSTANT_FORMAT.format(instant).equals(text)) {
                            return instant;
                        }
                    } catch (DateTimeParseException invalid) {
                        throw context.weirdStringException(text, Instant.class, "Invalid timestamp");
                    }
                    throw context.weirdStringException(text, Instant.class, "Expected a UTC millisecond timestamp");
                }
            })).build();
    private static final ObjectReader RESPONSE_READER = MAPPER.reader()
            .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private WireJson() {}

    // Jackson 3 ném ngoại lệ unchecked; giữ hợp đồng IOException của edge
    // để mọi caller fail-closed hiện có (catch IOException) vẫn đúng.
    static byte[] write(Object value) throws IOException {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (tools.jackson.core.JacksonException failure) {
            throw new IOException("JSON encode failed", failure);
        }
    }

    static <T> T read(byte[] body, Class<T> type) throws IOException {
        return readStrict(body, type);
    }

    static <T> T readStrict(byte[] body, Class<T> type) throws IOException {
        try {
            return MAPPER.readValue(body, type);
        } catch (tools.jackson.core.JacksonException failure) {
            throw new IOException("JSON decode failed", failure);
        }
    }

    static <T> T readResponse(byte[] body, Class<T> type) throws IOException {
        try {
            return RESPONSE_READER.forType(type).readValue(body);
        } catch (tools.jackson.core.JacksonException failure) {
            throw new IOException("JSON decode failed", failure);
        }
    }
}
