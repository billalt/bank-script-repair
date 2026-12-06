package local.bankscriptrepair.ngwi.worker.protocol;

import static local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException.Code.INVALID_LENGTH;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException.Code.INVALID_MESSAGE;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException.Code.IO_ERROR;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException.Code.MESSAGE_TOO_LARGE;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException.Code.TRUNCATED_FRAME;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;

import local.bankscriptrepair.bankscript.api.AccountSnapshot;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.bankscript.api.Transaction;
import local.bankscriptrepair.bankscript.api.TransactionType;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.ScriptFailure;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.Status;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class WorkerProtocolTest {
    private static final int VERSION = WorkerRequest.PROTOCOL_VERSION;
    private static final UUID RUN_ID = UUID.fromString("12345678-1234-4321-9876-123456789abc");
    private static final ScriptIdentity IDENTITY = new ScriptIdentity("mock-bank", "v1", "r1", "a".repeat(64));
    private static final Currency USD = Currency.getInstance("USD");
    private static final String CLASS_NAME = "example.bank.MockScript";
    private static final String BUNDLE = "/test-fixtures/mock-bank/r1";
    private static final String USERNAME = "user-" + UUID.randomUUID();
    private static final String PASSWORD = "value-" + UUID.randomUUID() + "-שלום";
    private static final String SELECTOR = "#element-" + UUID.randomUUID();
    private static final String PAGE_PATH = "/page-" + UUID.randomUUID();
    private static final String ACCOUNT_NUMBER = "012345678901";
    private static final BigDecimal BALANCE = new BigDecimal("9007199254740993.123456789012345678900");
    private static final BigDecimal AMOUNT = new BigDecimal("-0.000000000123456789012345678900");
    private static final String REQUEST_JSON = """
            {"protocolVersion":1,"runId":"%s","script":{
              "bankId":"mock-bank","scriptVersion":"v1","artifactRevision":"r1","artifactDigest":"%s"
            },"implementationClass":"%s","bundleLocation":"%s","config":{
              "baseUri":"http://127.0.0.1:8081","username":"%s","password":"%s",
              "launchTimeout":"PT10S","navigationTimeout":"PT2S","selectorTimeout":"PT0.025S"
            }}
            """.formatted(RUN_ID, IDENTITY.artifactDigest(), CLASS_NAME, BUNDLE, USERNAME, PASSWORD);

    private final WorkerProtocol protocol = new WorkerProtocol();

    @Test void stepIsNegotiatedAndNeverAppearsInAVersionOneResult() throws Exception {
        var protocol = new WorkerProtocol();
        var legacy = protocol.readRequest(jsonFrame(REQUEST_JSON));
        var optedIn = protocol.readRequest(jsonFrame(REQUEST_JSON.replace("\"protocolVersion\":1", "\"protocolVersion\":2")));
        var failure = new local.bankscriptrepair.bankscript.api.BankScriptException(legacy.script().bankId(),
                legacy.script().scriptVersion(), local.bankscriptrepair.bankscript.api.BankOperation.LOGIN, null,
                local.bankscriptrepair.bankscript.api.FailureReason.AUTHENTICATION_FAILED, null, "login.check-authentication");
        var legacyResult = WorkerResult.scriptFailure(legacy, failure);
        assertNull(legacyResult.scriptFailure().stepId());
        var framed = new ByteArrayOutputStream();
        protocol.writeResult(framed, WorkerResult.scriptFailure(optedIn, failure));
        assertEquals("login.check-authentication", protocol.readResult(input(framed.toByteArray())).scriptFailure().stepId());
    }

    @Test
    void roundTripsRequestIncludingTrustedConfiguration() throws Exception {
        var output = new ByteArrayOutputStream();
        protocol.writeRequest(output, request());

        byte[] frame = output.toByteArray();
        assertEquals(frame.length - Integer.BYTES, ByteBuffer.wrap(frame).getInt());
        WorkerRequest decoded = protocol.readRequest(input(frame));
        assertEquals(request(), decoded);
        assertTrue(PASSWORD.equals(decoded.config().password()));
        assertEquals(request(), protocol.readRequest(jsonFrame(REQUEST_JSON)));
    }

    @Test
    void roundTripsAllResultStatusesAndPreservesDecimalValueAndScale() throws Exception {
        BankScriptException originalFailure = scriptException();
        WorkerResult failure = WorkerResult.scriptFailure(request(), originalFailure);
        originalFailure.recordCleanupFailure(CleanupResource.BROWSER);

        var results = List.of(WorkerResult.success(request(), snapshot()), failure,
                WorkerResult.workerFailure(request(), WorkerFailureCode.SCRIPT_LOADING_FAILED));
        for (WorkerResult result : results) {
            WorkerResult decoded = protocol.readResult(input(encode(result)));
            assertEquals(result, decoded);
            assertEquals(RUN_ID, decoded.runId());
            assertEquals(IDENTITY, decoded.script());
        }

        var success = protocol.readResult(input(encode(results.getFirst())));
        assertEquals(BALANCE, success.snapshot().totalBalance());
        assertEquals(AMOUNT, success.snapshot().accounts().getFirst().transactions().getFirst().amount());
        assertEquals(List.of(CleanupResource.PAGE), failure.scriptFailure().cleanupFailures());
        assertNull(failure.snapshot());
        assertEquals(FailureReason.TIMEOUT, failure.scriptFailure().failureReason());
    }

    @ParameterizedTest(name = "exact enum name {0}")
    @MethodSource("protocolEnumValues")
    void acceptsOnlyExactEnumNames(String name, WorkerResult result) throws Exception {
        byte[] encoded = encode(result);
        assertEquals(result, protocol.readResult(input(encoded)));
        String json = json(encoded);
        String exact = "\"" + name + "\"";
        assertTrue(json.contains(exact));

        for (String invalid : List.of("\" " + name + "\"", "\"" + name + " \"",
                "\"\\t" + name + "\\n\"", "\"" + name.toLowerCase(Locale.ROOT) + "\"",
                "\"UNKNOWN_ENUM_VALUE\"", "0", "1.0", "\"0\"")) {
            assertSafeError(INVALID_MESSAGE, () -> protocol.readResult(jsonFrame(json.replace(exact, invalid))));
        }
    }

    private static Stream<Arguments> protocolEnumValues() {
        var success = WorkerResult.success(request(), snapshot());
        var scriptFailure = WorkerResult.scriptFailure(request(), scriptException());
        var workerFailure = WorkerResult.workerFailure(request(), WorkerFailureCode.SCRIPT_LOADING_FAILED);
        return Stream.of(Arguments.of(Status.WORKER_FAILURE.name(), workerFailure),
                Arguments.of(WorkerFailureCode.SCRIPT_LOADING_FAILED.name(), workerFailure),
                Arguments.of(BankOperation.LOGIN.name(), scriptFailure),
                Arguments.of(FailureReason.TIMEOUT.name(), scriptFailure),
                Arguments.of(CleanupResource.PAGE.name(), scriptFailure),
                Arguments.of(TransactionType.DEBIT.name(), success));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1})
    void enforcesNumericTokenLengthInBothDirections(int offset) throws Exception {
        int length = WorkerProtocol.MAX_NUMERIC_TOKEN_CHARS + offset;
        var empty = WorkerResult.success(request(), new BankSnapshot(BigDecimal.ZERO, USD, List.of()));
        String template = json(encode(empty));
        String placeholder = "\"totalBalance\":0";
        assertTrue(template.contains(placeholder));

        for (String token : numericTokens(length)) {
            assertEquals(length, token.length());
            BigDecimal value = new BigDecimal(token);
            assertEquals(token, value.toString());
            var result = WorkerResult.success(request(), new BankSnapshot(value, USD, List.of()));
            String incoming = template.replace(placeholder, "\"totalBalance\":" + token);

            if (offset <= 0) {
                byte[] encoded = encode(result);
                assertTrue(json(encoded).contains("\"totalBalance\":" + token + ","));
                assertEquals(result, protocol.readResult(input(encoded)));
                assertEquals(result, protocol.readResult(jsonFrame(incoming)));
            } else {
                var output = new ByteArrayOutputStream();
                protocol.writeRequest(output, request());
                byte[] previousFrame = output.toByteArray();
                assertSafeError(INVALID_MESSAGE, () -> protocol.writeResult(output, result));
                assertArrayEquals(previousFrame, output.toByteArray());
                assertSafeError(INVALID_MESSAGE, () -> protocol.readResult(jsonFrame(incoming)));
            }
        }
    }

    @Test
    void rejectsOversizedNestedAmountBeforeWritingAFrame() {
        BigDecimal oversized = new BigDecimal("1." + "0".repeat(WorkerProtocol.MAX_NUMERIC_TOKEN_CHARS - 1));
        var transaction = new Transaction("tx", "acc", LocalDate.of(2026, 11, 30), "Transfer", oversized, USD,
                TransactionType.CREDIT);
        var account = new AccountSnapshot("acc", ACCOUNT_NUMBER, "Checking", BALANCE, USD, List.of(transaction));
        var result = WorkerResult.success(request(), new BankSnapshot(BALANCE, USD, List.of(account)));
        var output = new ByteArrayOutputStream();

        assertSafeError(INVALID_MESSAGE, () -> protocol.writeResult(output, result));
        assertEquals(0, output.size());
    }

    @ParameterizedTest
    @MethodSource("supportedExponentValues")
    void roundTripsExponentBoundariesWithExactScale(String token, BigDecimal value) throws Exception {
        var result = WorkerResult.success(request(), new BankSnapshot(value, USD, List.of()));

        byte[] frame = encode(result);

        assertTrue(json(frame).contains("\"totalBalance\":" + token + ","));
        assertEquals(result, protocol.readResult(input(frame)));
    }

    private static Stream<Arguments> supportedExponentValues() {
        return Stream.of(
                Arguments.of("1E+2147483647", BigDecimal.valueOf(1, -Integer.MAX_VALUE)),
                Arguments.of("1.0E+2147483648", BigDecimal.valueOf(10, -Integer.MAX_VALUE)),
                Arguments.of("1E-2147483647", BigDecimal.valueOf(1, Integer.MAX_VALUE)),
                Arguments.of("-1.2300E-2147483643", BigDecimal.valueOf(-12300, Integer.MAX_VALUE)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1E+2147483648", "1E-2147483648", "1.0E-2147483647", "1E+9999999999"})
    void rejectsUnsupportedInputExponents(String token) throws Exception {
        var empty = WorkerResult.success(request(), new BankSnapshot(BigDecimal.ZERO, USD, List.of()));
        String template = json(encode(empty));
        String incoming = template.replace("\"totalBalance\":0,", "\"totalBalance\":" + token + ",");

        assertSafeError(INVALID_MESSAGE, () -> protocol.readResult(jsonFrame(incoming)));
    }

    @Test
    void rejectsMinimumScaleBeforeWritingAFrame() {
        var value = BigDecimal.valueOf(1, Integer.MIN_VALUE);
        var result = WorkerResult.success(request(), new BankSnapshot(value, USD, List.of()));
        var output = new ByteArrayOutputStream();

        assertSafeError(INVALID_MESSAGE, () -> protocol.writeResult(output, result));
        assertEquals(0, output.size());
    }

    private static List<String> numericTokens(int length) {
        return List.of("7".repeat(length), "-" + "7".repeat(length - 1),
                "-1." + "7".repeat(length - 5) + "00",
                "-1." + "7".repeat(length - 8) + "E+999",
                "-1." + "7".repeat(length - 8) + "E-999");
    }

    @Test
    void rejectsInvalidModelValuesAndDefensivelyCopiesCleanupLabels() {
        assertThrows(IllegalArgumentException.class,
                () -> new ScriptIdentity("mock-bank", "v1", "r1", "A".repeat(64)));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkerRequest(WorkerRequest.CLASSIFIED_PROTOCOL_VERSION + 1, RUN_ID, IDENTITY, CLASS_NAME, BUNDLE, request().config()));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkerRequest(VERSION, RUN_ID, IDENTITY, "example.bank.Bad\u200c",
                        BUNDLE, request().config()));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkerRequest(VERSION, RUN_ID, IDENTITY, CLASS_NAME,
                        "/test-fixtures/../escape", request().config()));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkerRequest(VERSION, RUN_ID, IDENTITY, CLASS_NAME,
                        "mock-bank/r1", request().config()));
        assertThrows(IllegalArgumentException.class,
                () -> WorkerResult.scriptFailure(request(), new BankScriptException("another-bank", "v1",
                        BankOperation.LOGIN, null, FailureReason.TIMEOUT, null)));

        var labels = new ArrayList<>(List.of(CleanupResource.PAGE));
        ScriptFailure failure = diagnostic(labels);
        labels.add(CleanupResource.BROWSER);
        assertEquals(List.of(CleanupResource.PAGE), failure.cleanupFailures());
        assertThrows(UnsupportedOperationException.class, () -> failure.cleanupFailures().clear());
        assertThrows(NullPointerException.class, () -> diagnostic(null));
        assertThrows(NullPointerException.class, () -> diagnostic(Arrays.asList(CleanupResource.PAGE, null)));
        assertThrows(IllegalArgumentException.class,
                () -> diagnostic(List.of(CleanupResource.PAGE, CleanupResource.PAGE)));
        assertThrows(IllegalArgumentException.class,
                () -> new ScriptFailure(BankOperation.LOGIN, "[value='example']", FailureReason.TIMEOUT, null,
                        List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new ScriptFailure(BankOperation.LOGIN, null, FailureReason.TIMEOUT, "/foo?bar=1",
                        List.of()));
    }

    @Test
    void rejectsMissingMixedOrMismatchedStatusPayloads() {
        for (Status status : Status.values()) {
            assertThrows(IllegalArgumentException.class,
                    () -> new WorkerResult(VERSION, RUN_ID, IDENTITY, status, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new WorkerResult(VERSION, RUN_ID, IDENTITY,
                    status, snapshot(), diagnostic(List.of()), WorkerFailureCode.CLEANUP_FAILED));
        }
        assertThrows(IllegalArgumentException.class, () -> new WorkerResult(VERSION, RUN_ID, IDENTITY,
                Status.WORKER_FAILURE, snapshot(), null, null));
        assertThrows(IllegalArgumentException.class, () -> new WorkerResult(VERSION, RUN_ID, IDENTITY,
                Status.SUCCESS, null, diagnostic(List.of()), null));
    }

    @ParameterizedTest(name = "invalid request {index}")
    @MethodSource("invalidRequests")
    void rejectsMalformedOrInvalidRequestJson(String json) {
        assertSafeError(INVALID_MESSAGE, () -> protocol.readRequest(jsonFrame(json)));
    }

    private static Stream<String> invalidRequests() {
        return Stream.of("null", "[]", "{", REQUEST_JSON + "{}", REQUEST_JSON + "null",
                REQUEST_JSON.replace("\"protocolVersion\":1,", ""),
                REQUEST_JSON.replace("\"protocolVersion\":1", "\"protocolVersion\":3"),
                REQUEST_JSON.replace("\"protocolVersion\":1", "\"protocolVersion\":null"),
                REQUEST_JSON.replace("\"protocolVersion\":1", "\"protocolVersion\":1.0"),
                REQUEST_JSON.replace("\"protocolVersion\":1", "\"protocolVersion\":\"1\""),
                REQUEST_JSON.replace("\"protocolVersion\":1", "\"protocolVersion\":1,\"protocolVersion\":1"),
                REQUEST_JSON.replace("\"protocolVersion\":1", "\"protocolVersion\":1,\"extra\":true"),
                REQUEST_JSON.replace("\"" + RUN_ID + "\"", "\"1-1-1-1-1\""),
                REQUEST_JSON.replace("\"config\":{", "\"config\":{\"extra\":null,"),
                REQUEST_JSON.replace("\"password\":\"%s\",".formatted(PASSWORD), ""),
                REQUEST_JSON.replace("\"" + PASSWORD + "\"", "null"),
                REQUEST_JSON.replace("\"" + PASSWORD + "\"", "true"),
                REQUEST_JSON.replace("\"" + PASSWORD + "\"", "123"),
                REQUEST_JSON.replace("\"" + PASSWORD + "\"", "1.1"),
                REQUEST_JSON.replace("\"" + PASSWORD + "\"", "[\"" + PASSWORD + "\"]"),
                REQUEST_JSON.replace("\"" + PASSWORD + "\"", "\"\", \"password\":\"" + PASSWORD + "\""),
                REQUEST_JSON.replace("\"PT10S\"", "10"),
                REQUEST_JSON.replace("\"PT0.025S\"", "\"PT0S\""),
                REQUEST_JSON.replace("\"http://127.0.0.1:8081\"", "\"http://malformed host\""));
    }

    @Test
    void rejectsInvalidNestedResultFieldsAndUnexpectedPayloads() throws Exception {
        String success = json(encode(WorkerResult.success(request(), snapshot())));
        String failure = json(encode(WorkerResult.scriptFailure(request(), scriptException())));
        for (String invalid : List.of(
                success.replace("\"SUCCESS\"", "0"),
                success.replace("\"SUCCESS\"", "\"TIMEOUT\""),
                success.replace("\"SUCCESS\"", "\"WORKER_FAILURE\""),
                success.replace("\"SUCCESS\"", "\"SUCCESS\",\"workerFailureCode\":\"CLEANUP_FAILED\""),
                success.replace("\"" + ACCOUNT_NUMBER + "\"", ACCOUNT_NUMBER.substring(1)),
                success.replace(BALANCE.toPlainString(), "\"" + BALANCE.toPlainString() + "\""),
                success.replace("\"USD\"", "[\"USD\"]"),
                success.replace("\"2026-11-30\"", "[2026,11,30]"),
                success.replace("\"DEBIT\"", "\"1\""),
                success.replace("\"snapshot\":{", "\"snapshot\":{\"unknown\":null,"),
                failure.replace("\"PAGE\"", "\"PAGE\",\"PAGE\""),
                failure.replace("\"PAGE\"", "null"),
                failure.replace("[\"PAGE\"]", "null"),
                failure.replace(SELECTOR, "form [name=username]"),
                failure.replace("\"" + PAGE_PATH + "\"", "\"" + PAGE_PATH + "?query=value\""))) {
            assertSafeError(INVALID_MESSAGE, () -> protocol.readResult(jsonFrame(invalid)));
        }
    }

    @Test
    void handlesMultipleFramesWithoutClosingOrReadingPastAFrame() throws Exception {
        var output = new ByteArrayOutputStream() {
            @Override
            public void close() {
                throw new AssertionError("Output stream belongs to caller");
            }
        };
        var result = WorkerResult.workerFailure(request(), WorkerFailureCode.CLEANUP_FAILED);
        protocol.writeRequest(output, request());
        protocol.writeResult(output, result);

        var input = new ByteArrayInputStream(output.toByteArray()) {
            @Override
            public void close() {
                throw new AssertionError("Input stream belongs to caller");
            }
        };
        assertEquals(request(), protocol.readRequest(input));
        assertEquals(result, protocol.readResult(input));
        assertEquals(0, input.available());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5})
    void rejectsTruncatedHeadersAndBodies(int frameBytes) {
        byte[] frame = frame("{}", StandardCharsets.UTF_8);
        assertSafeError(TRUNCATED_FRAME, () -> protocol.readRequest(input(Arrays.copyOf(frame, frameBytes))));
    }

    @Test
    void rejectsMalformedUtf8AndOtherEncodings() {
        byte[] malformed = {0, 0, 0, 4, '"', (byte) 0xc3, '(', '"'};
        assertSafeError(INVALID_MESSAGE, () -> protocol.readRequest(input(malformed)));
        assertSafeError(INVALID_MESSAGE, () -> protocol.readRequest(input(frame(REQUEST_JSON, StandardCharsets.UTF_16BE))));
    }

    @Test
    void boundsEncodedAndDecodedLengthsWithoutConsumingOversizeBody() throws Exception {
        var output = new ByteArrayOutputStream();
        protocol.writeRequest(output, request());
        byte[] frame = output.toByteArray();
        int payloadBytes = frame.length - Integer.BYTES;
        var exact = new WorkerProtocol(payloadBytes);
        var smaller = new WorkerProtocol(payloadBytes - 1);
        assertEquals(request(), exact.readRequest(input(frame)));
        var exactOutput = new ByteArrayOutputStream();
        exact.writeRequest(exactOutput, request());
        assertEquals(output.size(), exactOutput.size());

        var oversizedInput = input(frame);
        assertSafeError(MESSAGE_TOO_LARGE, () -> smaller.readRequest(oversizedInput));
        assertEquals(payloadBytes, oversizedInput.available());
        var oversizedOutput = new ByteArrayOutputStream();
        assertSafeError(MESSAGE_TOO_LARGE, () -> smaller.writeRequest(oversizedOutput, request()));
        assertEquals(0, oversizedOutput.size());
        assertSafeError(MESSAGE_TOO_LARGE, () -> new WorkerProtocol(1).writeRequest(oversizedOutput, request()));
        assertEquals(0, oversizedOutput.size());
        assertSafeError(MESSAGE_TOO_LARGE, () -> protocol.readRequest(input(new byte[]{-1, -1, -1, -1})));
        assertSafeError(INVALID_LENGTH, () -> protocol.readRequest(input(new byte[Integer.BYTES])));
        assertThrows(IllegalArgumentException.class, () -> new WorkerProtocol(0));
        assertThrows(IllegalArgumentException.class, () -> new WorkerProtocol(WorkerProtocol.MAX_MESSAGE_BYTES + 1));
    }

    @Test
    void logRepresentationsAndTransportErrorsOmitSensitiveValues() {
        var success = WorkerResult.success(request(), snapshot());
        var failure = WorkerResult.scriptFailure(request(), scriptException());
        for (Object value : List.of(request(), request().config(), success, failure, failure.scriptFailure())) {
            assertSafeText(value.toString());
        }

        assertSafeError(IO_ERROR, () -> protocol.readRequest(new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException(PASSWORD);
            }
        }));
        assertSafeError(IO_ERROR, () -> protocol.writeResult(new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                throw new IOException(ACCOUNT_NUMBER);
            }
        }, success));
        assertSafeError(INVALID_MESSAGE,
                () -> protocol.readRequest(jsonFrame(REQUEST_JSON + "\"Set-Cookie: " + PASSWORD + "\"")));
    }

    private static WorkerRequest request() {
        return new WorkerRequest(VERSION, RUN_ID, IDENTITY, CLASS_NAME, BUNDLE,
                new BankScriptConfig(URI.create("http://127.0.0.1:8081"), USERNAME, PASSWORD,
                        Duration.ofSeconds(10), Duration.ofSeconds(2), Duration.ofMillis(25)));
    }

    private static BankSnapshot snapshot() {
        var transaction = new Transaction("tx", "acc", LocalDate.of(2026, 11, 30), "Transfer €", AMOUNT, USD,
                TransactionType.DEBIT);
        var account = new AccountSnapshot("acc", ACCOUNT_NUMBER, "Checking", BALANCE, USD, List.of(transaction));
        return new BankSnapshot(BALANCE, USD, List.of(account));
    }

    private static BankScriptException scriptException() {
        var failure = new BankScriptException(IDENTITY.bankId(), IDENTITY.scriptVersion(), BankOperation.LOGIN,
                SELECTOR, FailureReason.TIMEOUT, PAGE_PATH);
        failure.recordCleanupFailure(CleanupResource.PAGE);
        return failure;
    }

    private static ScriptFailure diagnostic(List<CleanupResource> labels) {
        return new ScriptFailure(BankOperation.LOGIN, SELECTOR, FailureReason.TIMEOUT, PAGE_PATH, labels);
    }

    private byte[] encode(WorkerResult result) throws WorkerProtocolException {
        var output = new ByteArrayOutputStream();
        protocol.writeResult(output, result);
        return output.toByteArray();
    }

    private static String json(byte[] frame) {
        return new String(frame, Integer.BYTES, frame.length - Integer.BYTES, StandardCharsets.UTF_8);
    }

    private static ByteArrayInputStream jsonFrame(String json) {
        return input(frame(json, StandardCharsets.UTF_8));
    }

    private static byte[] frame(String json, java.nio.charset.Charset charset) {
        byte[] payload = json.getBytes(charset);
        return ByteBuffer.allocate(Integer.BYTES + payload.length).putInt(payload.length).put(payload).array();
    }

    private static ByteArrayInputStream input(byte[] frame) {
        return new ByteArrayInputStream(frame);
    }

    private static void assertSafeError(WorkerProtocolException.Code code, Executable decode) {
        var error = assertThrows(WorkerProtocolException.class, decode);
        assertEquals(code, error.code());
        assertEquals(code.name(), error.getMessage());
        assertNull(error.getCause());
        assertEquals(0, error.getSuppressed().length);
        assertSafeText(error.toString());
    }

    private static void assertSafeText(String text) {
        for (String sensitive : List.of(USERNAME, PASSWORD, SELECTOR, PAGE_PATH, ACCOUNT_NUMBER, CLASS_NAME,
                BUNDLE, "127.0.0.1", BALANCE.toPlainString())) {
            assertFalse(text.contains(sensitive), "Text contains a sensitive value");
        }
    }
}
