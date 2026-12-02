package local.bankscriptrepair.ngwi.worker.loading;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import javax.tools.ToolProvider;

import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.ngwi.worker.artifact.ArtifactVerifier;
import local.bankscriptrepair.ngwi.worker.artifact.VerifiedBundle;
import local.bankscriptrepair.ngwi.worker.loading.BankScriptLoadingException.Code;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BankScriptLoaderTest {
    private static final String NAME = "fixture.FixtureScript";
    private static final String ENTRY = "fixture/FixtureScript.class";
    private static final String DECLARATION = "public class FixtureScript implements BankScript";
    private static final String API_ENTRY = BankScript.class.getName().replace('.', '/') + ".class";

    @TempDir
    Path temp;

    private Path bundle;
    private Path staging;

    @BeforeEach
    void setUp() throws IOException {
        Path root = temp.toRealPath();
        bundle = Files.createDirectory(root.resolve("bundle"));
        staging = Files.createDirectory(root.resolve("staging"));
    }

    @Test
    void loadsOnlyVerifiedCopiesInManifestOrderAndSharesTheApi() throws Exception {
        Path classes = compile(fixture(DECLARATION, "public FixtureScript() { new Dependency(); }",
                "class Dependency {}"));
        Path first = jar("z-script.jar", Entry.read(classes, ENTRY));
        Path second = jar("a-dependency.jar", Entry.read(classes, ENTRY), Entry.read(classes, "fixture/Dependency.class"));
        VerifiedBundle verified = verify(first, second);
        var paths = verified.classpath();
        Files.delete(first);
        Files.delete(second);

        URLClassLoader classLoader;
        LoadedBankScript loaded = new BankScriptLoader().load(verified, NAME);
        try (loaded) {
            BankScript script = loaded.script();
            assertSame(BankScript.class, script.getClass().getInterfaces()[0]);
            assertNotSame(getClass().getClassLoader(), script.getClass().getClassLoader());
            classLoader = assertInstanceOf(URLClassLoader.class, script.getClass().getClassLoader());
            assertArrayEquals(new URL[]{paths.getFirst().toUri().toURL(), paths.getLast().toUri().toURL()},
                    classLoader.getURLs());
            assertEquals(paths.getFirst().toUri().toURL(),
                    script.getClass().getProtectionDomain().getCodeSource().getLocation());
            assertTrue(paths.stream().allMatch(Files::isRegularFile));
            assertEquals("fixture.Dependency", classLoader.loadClass("fixture.Dependency").getName());
        }
        assertThrows(IllegalStateException.class, loaded::script);
        assertNull(classLoader.findResource(ENTRY));
        assertTrue(paths.stream().noneMatch(Files::exists));
        assertEmptyStaging();
        loaded.close();
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void discoversVerifiedServicesAndRestoresContextLoader(boolean staticInitializer, boolean failAfterLookup)
            throws Exception {
        String lookup = "java.util.ServiceLoader.load(Service.class).findFirst().orElseThrow().verify();";
        if (failAfterLookup) {
            // Distinguish failure after successful discovery from a missing provider.
            lookup += " if (true) throw new NoClassDefFoundError(\"synthetic missing dependency\");";
        }
        String body = (staticInitializer ? "static { " : "public FixtureScript() { ") + lookup + " }\n" + """
                public interface Service {
                    void verify();
                }

                public static final class Provider implements Service {
                    public void verify() {}
                }
                """;
        Path classes = compile(fixture(DECLARATION, body, ""));
        Path script = jar("script.jar", Entry.read(classes, ENTRY),
                Entry.read(classes, "fixture/FixtureScript$Service.class"));
        Path dependency = jar("dependency.jar", Entry.read(classes, "fixture/FixtureScript$Provider.class"),
                new Entry("META-INF/services/" + NAME + "$Service", (NAME + "$Provider\n").getBytes(UTF_8)));
        VerifiedBundle verified = verify(script, dependency);

        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        ClassLoader caller = new ClassLoader(previous) {};
        thread.setContextClassLoader(caller);
        try {
            if (failAfterLookup) {
                assertFailure(Code.MISSING_DEPENDENCY, verified, NAME);
                assertSame(caller, thread.getContextClassLoader());
            } else {
                try (LoadedBankScript loaded = new BankScriptLoader().load(verified, NAME)) {
                    assertEquals(NAME, loaded.script().getClass().getName());
                    assertSame(caller, thread.getContextClassLoader());
                }
                assertEmptyStaging();
            }
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    @Test
    void rejectsParentOnlyImplementation() throws Exception {
        Path empty = jar("empty.jar");
        assertFailure(Code.IMPLEMENTATION_NOT_FOUND, verify(empty), ParentOnlyScript.class.getName());
    }

    @Test
    void rejectsMissingClassAndInvalidName() throws Exception {
        Path empty = jar("empty.jar");
        assertFailure(Code.IMPLEMENTATION_NOT_FOUND, verify(empty), NAME);
        assertFailure(Code.INVALID_IMPLEMENTATION_NAME, verify(empty), "synthetic credential marker");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "META-INF/versions/21/"})
    void rejectsCopiedApiClassesBeforeLoadingAnyScript(String prefix) throws Exception {
        Path classes = compile(fixture(DECLARATION, "", ""));
        byte[] sharedClass;
        try (var input = BankScript.class.getResourceAsStream("/" + API_ENTRY)) {
            sharedClass = input.readAllBytes();
        }
        Path script = jar("script.jar", Entry.read(classes, ENTRY));
        Path duplicate = jar("duplicate.jar", new Entry(prefix + API_ENTRY, sharedClass));

        assertFailure(Code.DUPLICATE_BANK_SCRIPT_API, verify(script, duplicate), NAME);
    }

    @ParameterizedTest
    @ValueSource(strings = {"public class FixtureScript", "class FixtureScript implements BankScript",
            "public abstract class FixtureScript implements BankScript"})
    void rejectsWrongTypeNonPublicAndAbstractImplementations(String declaration) throws Exception {
        Path classes = compile(fixture(declaration, "", ""));
        assertFailure(Code.INVALID_IMPLEMENTATION, verify(jar("script.jar", Entry.read(classes, ENTRY))), NAME);
    }

    @ParameterizedTest
    @ValueSource(strings = {"private FixtureScript() {}", "public FixtureScript(String value) {}"})
    void rejectsAnImplementationWithoutPublicNoArgConstructor(String constructor) throws Exception {
        Path classes = compile(fixture(DECLARATION, constructor, ""));
        assertFailure(Code.INVALID_CONSTRUCTOR, verify(jar("script.jar", Entry.read(classes, ENTRY))), NAME);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void classifiesMissingDependenciesDuringClassLinkingAndConstruction(boolean superclass) throws Exception {
        String declaration = superclass ? "public class FixtureScript extends Dependency implements BankScript"
                : DECLARATION;
        String constructor = superclass ? "" : "public FixtureScript() { new Dependency(); }";
        Path classes = compile(fixture(declaration, constructor, "class Dependency {}"));

        assertFailure(Code.MISSING_DEPENDENCY, verify(jar("script.jar", Entry.read(classes, ENTRY))), NAME);
    }

    @Test
    void doesNotBorrowWorkerClasspathDependencies() throws Exception {
        String constructor = "public FixtureScript() throws ClassNotFoundException {"
                + " Class.forName(\"org.junit.jupiter.api.Test\"); }";
        Path classes = compile(fixture(DECLARATION, constructor, ""));
        assertFailure(Code.MISSING_DEPENDENCY, verify(jar("script.jar", Entry.read(classes, ENTRY))), NAME);
    }

    @Test
    void classifiesIncompatibleClassBytes() throws Exception {
        Path script = jar("script.jar", new Entry(ENTRY, new byte[]{1, 2, 3}));
        assertFailure(Code.INCOMPATIBLE_IMPLEMENTATION, verify(script), NAME);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "public FixtureScript() { throw new RuntimeException(\"synthetic-secret-marker\"); }",
        "static { if (true) throw new RuntimeException(\"synthetic-secret-marker\"); }",
        "static { if (true) throw new Error(\"synthetic-secret-marker\"); }"
    })
    void sanitizesConstructorAndInitializerFailures(String body) throws Exception {
        Path classes = compile(fixture(DECLARATION, body, ""));
        var callerLoader = Thread.currentThread().getContextClassLoader();
        assertFailure(Code.INSTANTIATION_FAILED, verify(jar("script.jar", Entry.read(classes, ENTRY))), NAME);
        assertSame(callerLoader, Thread.currentThread().getContextClassLoader());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "public FixtureScript() { throw new OutOfMemoryError(\"simulated JVM error\"); }",
        "static { if (true) throw new InternalError(\"simulated JVM error\"); }"
    })
    void propagatesFatalJvmErrorsAndCleansUp(String body) throws Exception {
        Path classes = compile(fixture(DECLARATION, body, ""));
        var verified = verify(jar("script.jar", Entry.read(classes, ENTRY)));
        var paths = verified.classpath();
        var callerLoader = Thread.currentThread().getContextClassLoader();

        var fatal = assertThrows(VirtualMachineError.class, () -> new BankScriptLoader().load(verified, NAME));

        assertEquals("simulated JVM error", fatal.getMessage());
        assertSame(callerLoader, Thread.currentThread().getContextClassLoader());
        assertTrue(paths.stream().noneMatch(Files::exists));
        assertEmptyStaging();
    }

    @Test
    void rejectsABundleClosedBeforeLoad() throws Exception {
        var verified = verify(jar("empty.jar"));
        verified.close();
        assertFailure(Code.BUNDLE_UNAVAILABLE, verified, NAME);
    }

    private void assertFailure(Code code, VerifiedBundle bundle, String name) throws IOException {
        var paths = bundle.classpath();
        var error = assertThrows(BankScriptLoadingException.class, () -> new BankScriptLoader().load(bundle, name));
        assertEquals(code, error.code());
        assertEquals(code.name(), error.getMessage());
        assertNull(error.getCause());
        assertTrue(paths.stream().noneMatch(Files::exists));
        assertEmptyStaging();
    }

    private void assertEmptyStaging() throws IOException {
        try (var files = Files.list(staging)) {
            assertEquals(List.of(), files.toList());
        }
    }

    private Path compile(String source) throws Exception {
        Path file = Files.writeString(temp.resolve("FixtureScript.java"), source);
        Path classes = Files.createDirectory(temp.resolve("classes"));
        Path api = Path.of(BankScript.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        int status = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "21", "-cp", api.toString(), "-d", classes.toString(), file.toString());
        assertEquals(0, status, "Fixture compilation failed");
        return classes;
    }

    private static String fixture(String declaration, String body, String otherClasses) {
        return """
                package fixture;
                import local.bankscriptrepair.bankscript.api.*;
                %s {
                    %s
                    public BankSnapshot run(BankScriptConfig config) {
                        throw new AssertionError("Loader must not call run");
                    }
                }
                %s
                """.formatted(declaration, body, otherClasses);
    }

    private Path jar(String name, Entry... entries) throws IOException {
        Path target = bundle.resolve(name);
        try (var output = new JarOutputStream(Files.newOutputStream(target))) {
            for (Entry entry : entries) {
                output.putNextEntry(new JarEntry(entry.name()));
                output.write(entry.bytes());
                output.closeEntry();
            }
        }
        return target;
    }

    private VerifiedBundle verify(Path... jars) throws Exception {
        var manifest = new StringBuilder();
        for (Path jar : jars) {
            manifest.append(sha256(Files.readAllBytes(jar))).append("  ").append(jar.getFileName()).append('\n');
        }
        byte[] bytes = manifest.toString().getBytes(UTF_8);
        Files.write(bundle.resolve("bundle.sha256"), bytes);
        return new ArtifactVerifier().verify(bundle, sha256(bytes), staging);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private record Entry(String name, byte[] bytes) {
        static Entry read(Path classes, String path) throws IOException {
            return new Entry(path, Files.readAllBytes(classes.resolve(path)));
        }
    }

    public static final class ParentOnlyScript implements BankScript {
        @Override
        public BankSnapshot run(BankScriptConfig config) {
            throw new AssertionError("Loader must not call run");
        }
    }
}
