package local.bankscriptrepair.ngwi.worker.protocol;

import static local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException.Code.INVALID_LENGTH;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException.Code.INVALID_MESSAGE;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException.Code.IO_ERROR;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException.Code.MESSAGE_TOO_LARGE;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException.Code.TRUNCATED_FRAME;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Currency;
import java.util.UUID;
import java.util.function.Function;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.bankscript.api.TransactionType;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.Status;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.type.LogicalType;

/** Reads and writes one frame at a time. The caller owns each stream and its deadline. */
public final class WorkerProtocol {
    public static final int DEFAULT_MAX_MESSAGE_BYTES = 1024 * 1024;
    public static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;

    static final int MAX_NUMERIC_TOKEN_CHARS = 1_000;

    // Result evidence is an opaque string. Wrong-shaped evidence can contain numbers, so defer the
    // stricter numeric limit to validation of the core fields. The outer frame is still size-bounded.
    private static final JsonFactory RESULT_FRAMES = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNumberLength(MAX_MESSAGE_BYTES).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .build();

    static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxNumberLength(MAX_NUMERIC_TOKEN_CHARS)
                            .build())
                    .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS, DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .withCoercionConfig(BigDecimal.class, config -> config
                    .setCoercion(CoercionInputShape.String, CoercionAction.Fail))
            .addModule(new SimpleModule()
                    .addDeserializer(UUID.class, stringValue(UUID.class, WorkerProtocol::parseUuid))
                    .addDeserializer(URI.class, stringValue(URI.class, URI::create))
                    .addDeserializer(Duration.class, stringValue(Duration.class, Duration::parse))
                    .addDeserializer(LocalDate.class, stringValue(LocalDate.class, LocalDate::parse))
                    .addDeserializer(Currency.class, stringValue(Currency.class, Currency::getInstance))
                    .addDeserializer(Status.class, exactEnum(Status.class))
                    .addDeserializer(WorkerFailureCode.class, exactEnum(WorkerFailureCode.class))
                    .addDeserializer(BankOperation.class, exactEnum(BankOperation.class))
                    .addDeserializer(Outcome.class, exactEnum(Outcome.class))
                    .addDeserializer(PageRole.class, exactEnum(PageRole.class))
                    .addDeserializer(FailureReason.class, exactEnum(FailureReason.class))
                    .addDeserializer(CleanupResource.class, exactEnum(CleanupResource.class))
                    .addDeserializer(TransactionType.class, exactEnum(TransactionType.class)))
            .build();

    private final int maxMessageBytes;

    public WorkerProtocol() {
        this(DEFAULT_MAX_MESSAGE_BYTES);
    }

    public WorkerProtocol(int maxMessageBytes) {
        if (maxMessageBytes < 1 || maxMessageBytes > MAX_MESSAGE_BYTES) {
            throw new IllegalArgumentException("Invalid worker message size limit");
        }
        this.maxMessageBytes = maxMessageBytes;
    }

    public WorkerRequest readRequest(InputStream input) throws WorkerProtocolException {
        return read(input, WorkerRequest.class);
    }

    public WorkerResult readResult(InputStream input) throws WorkerProtocolException {
        return read(input, WorkerResult.class);
    }

    public void writeRequest(OutputStream output, WorkerRequest request) throws WorkerProtocolException {
        write(output, request);
    }

    public void writeResult(OutputStream output, WorkerResult result) throws WorkerProtocolException {
        try {
            write(output, result);
        } catch (WorkerProtocolException error) {
            if (result == null || result.evidence() == null || error.code() == IO_ERROR) throw error;
            if (error.code() == MESSAGE_TOO_LARGE) {
                String failures = SnapshotEvidence.failureOnly(result.evidence());
                if (failures != null) {
                    try {
                        write(output, result.withEvidence(failures));
                        return;
                    } catch (WorkerProtocolException retry) {
                        if (retry.code() == IO_ERROR) throw retry;
                    }
                }
            }
            // The encoder buffers before writing. Fall back to the core result if evidence cannot fit.
            write(output, result.withEvidence(null));
        }
    }

    private <T> T read(InputStream input, Class<T> type) throws WorkerProtocolException {
        var stream = new DataInputStream(input);
        byte[] bytes;
        try {
            long length = Integer.toUnsignedLong(stream.readInt());
            if (length == 0) {
                throw new WorkerProtocolException(INVALID_LENGTH);
            }
            if (length > maxMessageBytes) {
                throw new WorkerProtocolException(MESSAGE_TOO_LARGE);
            }
            bytes = new byte[(int) length];
            stream.readFully(bytes);
        } catch (WorkerProtocolException error) {
            throw error;
        } catch (EOFException error) {
            throw new WorkerProtocolException(TRUNCATED_FRAME);
        } catch (IOException error) {
            throw new WorkerProtocolException(IO_ERROR);
        }
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            boolean resultFrame = type == WorkerResult.class;
            try (JsonParser parser = createFrameParser(json, resultFrame)) {
                validateNumericTokens(parser, resultFrame);
            }
            try (JsonParser parser = createFrameParser(json, resultFrame)) {
                T value = JSON.readValue(parser, type);
                if (value != null) {
                    return value;
                }
            }
        } catch (CharacterCodingException | JacksonException error) {
            // Parser errors may include credentials, banking data, or other sensitive fields.
        }
        throw new WorkerProtocolException(INVALID_MESSAGE);
    }

    private static JsonParser createFrameParser(String json, boolean resultFrame) {
        return resultFrame ? RESULT_FRAMES.createParser(json) : JSON.createParser(json);
    }

    private void write(OutputStream output, Object value) throws WorkerProtocolException {
        if (value == null) {
            throw new WorkerProtocolException(INVALID_MESSAGE);
        }
        var buffer = new FrameBuffer(maxMessageBytes);
        byte[] payload;
        try {
            JSON.writeValue(buffer, value);
            payload = buffer.bytes.toByteArray();
            try (JsonParser parser = JSON.createParser(payload)) {
                validateNumericTokens(parser, false);
            }
        } catch (JacksonException error) {
            throw new WorkerProtocolException(buffer.exceeded ? MESSAGE_TOO_LARGE : INVALID_MESSAGE);
        }
        try {
            new DataOutputStream(output).writeInt(payload.length);
            output.write(payload);
        } catch (IOException error) {
            throw new WorkerProtocolException(IO_ERROR);
        }
    }

    private static void validateNumericTokens(JsonParser parser, boolean resultFrame) throws WorkerProtocolException {
        for (JsonToken token; (token = parser.nextToken()) != null;) {
            if (resultFrame && token == JsonToken.PROPERTY_NAME && "evidence".equals(parser.currentName())
                    && parser.streamReadContext().getParent().inRoot()) {
                // This top-level field is not part of the bank result. Its decoder accepts only strings.
                parser.nextToken();
                parser.skipChildren();
                continue;
            }
            if (token.isNumeric() && parser.getStringLength() > MAX_NUMERIC_TOKEN_CHARS) {
                throw new WorkerProtocolException(INVALID_MESSAGE);
            }
            if (token == JsonToken.VALUE_NUMBER_FLOAT) {
                try {
                    // Use the decoder's decimal parser to check whether the token is representable.
                    parser.getDecimalValue();
                } catch (NumberFormatException error) {
                    throw new WorkerProtocolException(INVALID_MESSAGE);
                }
            }
        }
    }

    private static UUID parseUuid(String text) {
        UUID uuid = UUID.fromString(text);
        if (!uuid.toString().equalsIgnoreCase(text)) {
            throw new IllegalArgumentException("Invalid run ID");
        }
        return uuid;
    }

    private static <E extends Enum<E>> ValueDeserializer<E> exactEnum(Class<E> type) {
        return stringValue(type, name -> Enum.valueOf(type, name));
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

    /** Validate the encoded size before emitting a frame header to the caller's stream. */
    private static final class FrameBuffer extends OutputStream {
        private final ByteArrayOutputStream bytes;
        private final int limit;
        private boolean exceeded;

        private FrameBuffer(int limit) {
            this.bytes = new ByteArrayOutputStream(Math.min(1024, limit));
            this.limit = limit;
        }

        @Override
        public void write(int value) throws IOException {
            checkSize(1);
            bytes.write(value);
        }

        @Override
        public void write(byte[] values, int offset, int length) throws IOException {
            checkSize(length);
            bytes.write(values, offset, length);
        }

        private void checkSize(int length) throws IOException {
            if (length > limit - bytes.size()) {
                exceeded = true;
                throw new IOException("Worker message exceeds size limit");
            }
        }
    }
}
