package local.bankscriptrepair.ngwi.worker.loading;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.jar.JarFile;

import javax.lang.model.SourceVersion;

import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.ngwi.worker.artifact.VerifiedBundle;
import local.bankscriptrepair.ngwi.worker.loading.BankScriptLoadingException.Code;

/** Loads one configured implementation from the private verified classpath. */
public final class BankScriptLoader {
    private static final String API_PACKAGE = BankScript.class.getPackageName() + ".";
    private static final String API_ENTRY_PREFIX = API_PACKAGE.replace('.', '/');
    private static final String VERSIONED_ENTRY_PREFIX = "META-INF/versions/";

    /**
     * Takes ownership of the bundle, including when loading fails. Close the returned handle
     * after using the script to release the class loader and its staged JARs in that order.
     */
    public LoadedBankScript load(VerifiedBundle bundle, String implementationClass) throws BankScriptLoadingException {
        if (bundle == null) {
            throw failure(Code.BUNDLE_UNAVAILABLE);
        }

        BundleLoader loader = null;
        try {
            if (implementationClass == null || !implementationClass.contains(".")
                    || implementationClass.startsWith(API_PACKAGE)
                    || !SourceVersion.isName(implementationClass, SourceVersion.RELEASE_21)
                    || implementationClass.codePoints().anyMatch(Character::isIdentifierIgnorable)) {
                throw failure(Code.INVALID_IMPLEMENTATION_NAME);
            }
            URL[] urls = new URL[bundle.classpath().size()];
            int index = 0;
            for (Path jar : bundle.classpath()) {
                rejectEmbeddedApi(jar);
                urls[index++] = jar.toUri().toURL();
            }
            loader = new BundleLoader(urls);
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            thread.setContextClassLoader(loader);
            try {
                Constructor<? extends BankScript> constructor = implementationConstructor(loader, implementationClass);
                return new LoadedBankScript(loader, bundle, instantiate(constructor));
            } finally {
                thread.setContextClassLoader(previous);
            }
        } catch (VirtualMachineError fatal) {
            closeAfterFailure(loader, bundle, fatal);
            throw fatal;
        } catch (BankScriptLoadingException error) {
            closeAfterFailure(loader, bundle, error);
            throw error;
        } catch (IOException | SecurityException error) {
            var safe = failure(Code.BUNDLE_UNAVAILABLE);
            closeAfterFailure(loader, bundle, safe);
            throw safe;
        } catch (LinkageError | RuntimeException error) {
            var safe = failure(classifyLoadError(error));
            closeAfterFailure(loader, bundle, safe);
            throw safe;
        }
    }

    private static Constructor<? extends BankScript> implementationConstructor(BundleLoader loader, String name)
            throws BankScriptLoadingException {
        Class<?> implementation;
        try {
            implementation = loader.findImplementation(name);
        } catch (ClassNotFoundException error) {
            throw failure(Code.IMPLEMENTATION_NOT_FOUND);
        }

        var source = implementation.getProtectionDomain().getCodeSource();
        if (implementation.getClassLoader() != loader || source == null || source.getLocation() == null
                || Arrays.stream(loader.getURLs()).noneMatch(url ->
                        url.toExternalForm().equals(source.getLocation().toExternalForm()))) {
            throw failure(Code.INVALID_IMPLEMENTATION);
        }

        int modifiers = implementation.getModifiers();
        if (!BankScript.class.isAssignableFrom(implementation)
                || !Modifier.isPublic(modifiers) || Modifier.isAbstract(modifiers)) {
            throw failure(Code.INVALID_IMPLEMENTATION);
        }
        try {
            return implementation.asSubclass(BankScript.class).getConstructor();
        } catch (NoSuchMethodException error) {
            throw failure(Code.INVALID_CONSTRUCTOR);
        }
    }

    private static BankScript instantiate(Constructor<? extends BankScript> constructor)
            throws BankScriptLoadingException {
        try {
            return constructor.newInstance();
        } catch (InvocationTargetException error) {
            Throwable thrown = error.getCause();
            if (thrown instanceof VirtualMachineError fatal) {
                throw fatal;
            }
            if (thrown instanceof LinkageError || thrown instanceof ClassNotFoundException) {
                throw failure(classifyLoadError(thrown));
            }
            throw failure(Code.INSTANTIATION_FAILED);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Error error) {
            throw failure(error instanceof LinkageError ? classifyLoadError(error) : Code.INSTANTIATION_FAILED);
        } catch (ReflectiveOperationException error) {
            throw failure(Code.INVALID_CONSTRUCTOR);
        }
    }

    private static Code classifyLoadError(Throwable error) {
        if (error instanceof ExceptionInInitializerError) {
            return Code.INSTANTIATION_FAILED;
        }
        return error instanceof NoClassDefFoundError || error instanceof ClassNotFoundException
                ? Code.MISSING_DEPENDENCY : Code.INCOMPATIBLE_IMPLEMENTATION;
    }

    private static void rejectEmbeddedApi(Path file) throws IOException, BankScriptLoadingException {
        boolean containsApi;
        try (var jar = new JarFile(file.toFile(), false)) {
            containsApi = jar.stream().anyMatch(entry -> isApiClass(entry.getName()));
        }
        if (containsApi) {
            throw failure(Code.DUPLICATE_BANK_SCRIPT_API);
        }
    }

    private static boolean isApiClass(String name) {
        if (name.startsWith(VERSIONED_ENTRY_PREFIX)) {
            int slash = name.indexOf('/', VERSIONED_ENTRY_PREFIX.length());
            if (slash >= 0) {
                name = name.substring(slash + 1);
            }
        }
        return name.startsWith(API_ENTRY_PREFIX) && name.endsWith(".class");
    }

    private static void closeAfterFailure(URLClassLoader loader, VerifiedBundle bundle, Throwable error) {
        try {
            LoadedBankScript.closeResources(loader, bundle);
        } catch (BankScriptLoadingException cleanup) {
            error.addSuppressed(cleanup);
        }
    }

    private static BankScriptLoadingException failure(Code code) {
        return new BankScriptLoadingException(code);
    }

    private static final class BundleLoader extends URLClassLoader {
        BundleLoader(URL[] urls) {
            super(urls, new SharedApiParent());
        }

        Class<?> findImplementation(String name) throws ClassNotFoundException {
            return findClass(name);
        }
    }

    /** Supplies platform classes and the worker's BankScript API to the bundle. */
    private static final class SharedApiParent extends ClassLoader {
        SharedApiParent() {
            super(ClassLoader.getPlatformClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith(API_PACKAGE)) {
                return BankScript.class.getClassLoader().loadClass(name);
            }
            return super.loadClass(name, resolve);
        }
    }
}
