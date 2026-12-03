package local.bankscriptrepair.ngwi.registry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BankScriptRegistryTest {
    private static final String CLASS_NAME = "local.bankscriptrepair.mockbank.v1.MockBankV1Script";
    private static final String DIGEST = "a".repeat(64);
    private static final String FIRST_SCRIPT = script("v1", "rev-1", "mock-bank/v1/rev-1", DIGEST);
    private static final String FIRST_BANK = bank("mock-bank", "v1", FIRST_SCRIPT);

    @TempDir
    Path temp;

    private Path catalog;
    private Path root;
    private BankScriptRegistry registry;

    @BeforeEach
    void prepare() throws IOException {
        root = Files.createDirectory(temp.resolve("artifacts")).toRealPath();
        Files.createDirectories(root.resolve("mock-bank/v1/rev-1"));
        catalog = temp.resolve("catalog.json");
        registry = new BankScriptRegistry(catalog, root);
    }

    @Test
    void resolvesMultipleBanksAndExplicitOrDefaultVersions() throws IOException {
        Files.createDirectories(root.resolve("mock-bank/v2/rev-2"));
        Files.createDirectories(root.resolve("another-bank/v1/rev-3"));
        String secondVersion = script("v2", "rev-2", "mock-bank/v2/rev-2", DIGEST);
        String otherBankScript = script("v1", "rev-3", "another-bank/v1/rev-3", DIGEST);
        write(catalog(bank("mock-bank", "v2", FIRST_SCRIPT, secondVersion),
                bank("another-bank", "v1", otherBankScript)));

        assertEquals(new ScriptRegistration("mock-bank", "v1", CLASS_NAME, "rev-1",
                root.resolve("mock-bank/v1/rev-1"), DIGEST), registry.resolve("mock-bank", "v1"));
        assertEquals("v2", registry.resolve("mock-bank").scriptVersion());
        assertEquals("rev-3", registry.resolve("another-bank").artifactRevision());
        assertEquals(List.of(
                new BankScriptRegistry.ScriptSummary("another-bank", "v1", "rev-3", DIGEST, true),
                new BankScriptRegistry.ScriptSummary("mock-bank", "v1", "rev-1", DIGEST, false),
                new BankScriptRegistry.ScriptSummary("mock-bank", "v2", "rev-2", DIGEST, true)), registry.list());
    }

    @Test
    void rejectsUnknownBankAndVersion() throws IOException {
        write(catalog(FIRST_BANK));

        var unknownBank = assertThrows(NoSuchElementException.class, () -> registry.resolve("unknown"));
        assertEquals("Unknown bank", unknownBank.getMessage());
        var unknownVersion = assertThrows(NoSuchElementException.class, () -> registry.resolve("mock-bank", "v9"));
        assertEquals("Unknown script version", unknownVersion.getMessage());
    }

    @Test
    void rejectsDuplicateBanksAndVersions() throws IOException {
        assertInvalid(catalog(FIRST_BANK, FIRST_BANK));
        assertInvalid(catalog(bank("mock-bank", "v1", FIRST_SCRIPT, FIRST_SCRIPT)));
    }

    @Test
    void rejectsUnknownDefaultAndEmptyScriptLists() throws IOException {
        assertInvalid(catalog(bank("mock-bank", "v9", FIRST_SCRIPT)));
        assertInvalid(catalog(bank("mock-bank", "v1")));
    }

    @Test
    void rejectsMalformedFieldsAndMissingValues() throws IOException {
        for (String invalid : new String[] {
                FIRST_BANK.replace("\"mock-bank\"", "\"\""),
                FIRST_BANK.replace("\"v1\"", "1"),
                FIRST_BANK.replace("\"bankId\":\"mock-bank\",", ""),
                FIRST_BANK.replace("\"defaultVersion\":\"v1\",", ""),
                FIRST_BANK.replace("\"defaultVersion\":\"v1\"", "\"defaultVersion\":null"),
                FIRST_BANK.replace("\"rev-1\"", "\"../rev-1\""),
                FIRST_BANK.replace(CLASS_NAME, "invalid.package.class"),
                FIRST_BANK.replace(DIGEST, "no-digest"),
                FIRST_BANK.replace(DIGEST, DIGEST.toUpperCase(java.util.Locale.ROOT)),
                "\"unexpected\""
        }) {
            assertInvalid(catalog(invalid));
        }
    }

    @Test
    void rejectsUnknownPropertiesWithoutEchoingCatalogValues() throws IOException {
        String entryWithExtraField = FIRST_SCRIPT.replace("{", "{\"password\":\"synthetic-marker\",");
        var failure = assertInvalid(catalog(bank("mock-bank", "v1", entryWithExtraField)));

        assertFalse(failure.getMessage().contains("synthetic-marker"));
        assertNull(failure.getCause());
    }

    @Test
    void rejectsMalformedJsonAndTrailingContent() throws IOException {
        assertInvalid("{");
        assertInvalid("null");
        assertInvalid(catalog());
        assertInvalid(catalog((String) null));
        assertInvalid(catalog(FIRST_BANK) + "{}");
    }

    @Test
    void rejectsDuplicateJsonFieldInOtherwiseValidScript() throws IOException {
        String duplicate = FIRST_SCRIPT.replace("\"scriptVersion\":\"v1\",",
                "\"scriptVersion\":\"v1\",\"scriptVersion\":\"v1\",");
        var failure = assertInvalid(catalog(bank("mock-bank", "v1", duplicate)));

        assertEquals("Invalid script catalog: expected the catalog JSON schema", failure.getMessage());
    }

    @Test
    void acceptsValidCatalogAtSizeLimitAndRejectsOneAdditionalByte() throws IOException {
        int limit = 256 * 1024;
        String json = catalog(FIRST_BANK);
        String atLimit = json + " ".repeat(limit - json.getBytes(UTF_8).length);
        write(atLimit);

        assertEquals(limit, Files.size(catalog));
        assertEquals(new ScriptRegistration("mock-bank", "v1", CLASS_NAME, "rev-1",
                root.resolve("mock-bank/v1/rev-1"), DIGEST), registry.resolve("mock-bank"));

        var failure = assertInvalid(atLimit + " ");
        assertEquals(limit + 1, Files.size(catalog));
        assertEquals("Invalid script catalog: size limit exceeded", failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"001b", "200c"})
    void rejectsIdentifierIgnorableCharactersInImplementationNames(String escapedCodePoint) throws IOException {
        String name = CLASS_NAME + "\\" + "u" + escapedCodePoint;
        var failure = assertInvalid(catalog(FIRST_BANK.replace(CLASS_NAME, name)));

        assertEquals("Invalid script catalog: invalid implementation class name", failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ".", "/tmp/bundle", "../outside", "mock-bank/../v1", "mock-bank/./v1",
            "mock-bank//v1", "mock-bank/v1/", "C:/bundle", "mock-bank\\v1", "mock-bank/%2e%2e",
            "mock-bank/v1/missing"})
    void rejectsInvalidBundleLocations(String location) throws IOException {
        assertInvalid(catalog(bank("mock-bank", "v1", script("v1", "rev-1", location, DIGEST))));
    }

    @Test
    void rejectsSymlinksAndNonDirectoryBundles() throws IOException {
        Path outside = Files.createDirectories(temp.resolve("outside/v1"));
        Files.createSymbolicLink(root.resolve("external"), outside.getParent());
        Files.createSymbolicLink(root.resolve("alias"), root.resolve("mock-bank/v1/rev-1"));
        Files.createFile(root.resolve("not-directory.jar"));

        for (String location : new String[] {"external/v1", "alias", "not-directory.jar"}) {
            assertInvalid(catalog(bank("mock-bank", "v1", script("v1", "rev-1", location, DIGEST))));
        }
    }

    @Test
    void atomicReplacementChangesFutureLookupsAndPreservesEarlierSelections() throws IOException {
        write(catalog(FIRST_BANK));
        var earlier = registry.resolve("mock-bank");
        Path newBundle = Files.createDirectories(root.resolve("mock-bank/v1/rev-2"));
        String nextDigest = "b".repeat(64);

        replaceCatalog(catalog(bank("mock-bank", "v1", script("v1", "rev-2", "mock-bank/v1/rev-2", nextDigest))));
        var latest = registry.resolve("mock-bank");
        assertEquals("rev-2", latest.artifactRevision());
        assertEquals(newBundle, latest.bundleLocation());
        assertEquals(nextDigest, latest.artifactDigest());

        replaceCatalog("{");
        assertThrows(IllegalArgumentException.class, () -> registry.resolve("mock-bank"));
        assertEquals("rev-1", earlier.artifactRevision());
        assertEquals(root.resolve("mock-bank/v1/rev-1"), earlier.bundleLocation());
        assertEquals(DIGEST, earlier.artifactDigest());
    }

    @Test
    void concurrentReadersSeeOnlyCompleteRegistrationsDuringAtomicPublication() throws Exception {
        String original = catalog(FIRST_BANK);
        write(original);
        String nextClass = "local.bankscriptrepair.mockbank.v2.MockBankV2Script";
        String nextDigest = "b".repeat(64);
        Path nextBundle = Files.createDirectories(root.resolve("mock-bank/v2/rev-2"));
        String replacement = catalog(bank("mock-bank", "v2",
                script("v2", "rev-2", "mock-bank/v2/rev-2", nextDigest).replace(CLASS_NAME, nextClass)));
        Set<ScriptRegistration> expected = Set.of(
                new ScriptRegistration("mock-bank", "v1", CLASS_NAME, "rev-1",
                        root.resolve("mock-bank/v1/rev-1"), DIGEST),
                new ScriptRegistration("mock-bank", "v2", nextClass, "rev-2", nextBundle, nextDigest));

        int readers = 3;
        int rounds = 64;
        var barrier = new CyclicBarrier(readers + 1);
        var tasks = new ArrayList<Callable<Void>>();
        tasks.add(() -> {
            for (int round = 0; round < rounds; round++) {
                barrier.await(5, SECONDS);
                replaceCatalog(round % 2 == 0 ? replacement : original);
                barrier.await(5, SECONDS);
            }
            return null;
        });
        for (int reader = 0; reader < readers; reader++) {
            tasks.add(() -> {
                for (int round = 0; round < rounds; round++) {
                    barrier.await(5, SECONDS);
                    var resolved = registry.resolve("mock-bank");
                    assertTrue(expected.contains(resolved), () -> "Unexpected registration " + resolved);
                    barrier.await(5, SECONDS);
                }
                return null;
            });
        }

        var executor = Executors.newFixedThreadPool(tasks.size(), Thread.ofPlatform().daemon().factory());
        try {
            for (var outcome : executor.invokeAll(tasks, 10, SECONDS)) {
                outcome.get();
            }
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, SECONDS), "Catalog test tasks did not stop");
        }
    }

    private void replaceCatalog(String json) throws IOException {
        Path replacement = Files.writeString(temp.resolve("catalog.next"), json);
        Files.move(replacement, catalog, ATOMIC_MOVE, REPLACE_EXISTING);
    }

    private void write(String json) throws IOException {
        Files.writeString(catalog, json);
    }

    private IllegalArgumentException assertInvalid(String json) throws IOException {
        write(json);
        return assertThrows(IllegalArgumentException.class, () -> registry.resolve("mock-bank", "v1"));
    }

    private static String catalog(String... banks) {
        return "{\"banks\":[" + String.join(",", banks) + "]}";
    }

    private static String bank(String id, String defaultVersion, String... scripts) {
        return "{\"bankId\":\"%s\",\"defaultVersion\":\"%s\",\"scripts\":[%s]}"
                .formatted(id, defaultVersion, String.join(",", scripts));
    }

    private static String script(String version, String revision, String bundle, String digest) {
        return """
                {"scriptVersion":"%s","implementationClass":"%s","artifactRevision":"%s",
                 "bundleLocation":"%s","artifactDigest":"%s"}
                """.formatted(version, CLASS_NAME, revision, bundle.replace("\\", "\\\\"), digest);
    }
}
