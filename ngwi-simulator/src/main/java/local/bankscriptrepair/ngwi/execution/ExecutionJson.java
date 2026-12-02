package local.bankscriptrepair.ngwi.execution;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Currency;
import java.util.UUID;
import java.util.function.Function;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.type.LogicalType;

/** Strict JSON decoding for execution models without changing the application-wide mapper. */
public final class ExecutionJson {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .withCoercionConfig(BigDecimal.class, config -> config
                    .setCoercion(CoercionInputShape.String, CoercionAction.Fail))
            .addModule(new SimpleModule()
                    .addDeserializer(UUID.class, stringValue(UUID.class, UUID::fromString))
                    .addDeserializer(Duration.class, stringValue(Duration.class, Duration::parse))
                    .addDeserializer(LocalDate.class, stringValue(LocalDate.class, LocalDate::parse))
                    .addDeserializer(Currency.class, stringValue(Currency.class, Currency::getInstance)))
            .build();

    private ExecutionJson() {
    }

    public static RunRequest decodeRequest(String json) {
        return decode(json, RunRequest.class, "Invalid execution request JSON");
    }

    public static RunOutcome decodeOutcome(String json) {
        return decode(json, RunOutcome.class, "Invalid execution outcome JSON");
    }

    private static <T> T decode(String json, Class<T> type, String errorMessage) {
        if (json != null) {
            try {
                T result = JSON.readValue(json, type);
                if (result != null) {
                    return result;
                }
            } catch (JacksonException error) {
                // Parser diagnostics can contain raw input. Only report the fixed error below.
            }
        }
        throw new IllegalArgumentException(errorMessage);
    }

    private static <T> ValueDeserializer<T> stringValue(Class<T> type, Function<String, T> parse) {
        return new ValueDeserializer<>() {
            @Override
            public T deserialize(JsonParser parser, DeserializationContext context) {
                if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                    return context.reportInputMismatch(type, "Expected a JSON string");
                }
                try {
                    return parse.apply(parser.getString());
                } catch (IllegalArgumentException | DateTimeException error) {
                    return context.reportInputMismatch(type, "Invalid string value");
                }
            }
        };
    }
}
