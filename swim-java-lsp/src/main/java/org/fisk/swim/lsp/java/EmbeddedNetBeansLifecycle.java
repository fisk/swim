package org.fisk.swim.lsp.java;

import java.lang.reflect.Field;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.ResponseCache;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;
import java.util.logging.Filter;

/**
 * Loaded privately into the embedded runtime's unnamed module. NetBeans' launcher
 * opens the JDK packages to ALL-UNNAMED; the editor's named module stays closed.
 * No process exit, Thread.stop, or access to another runtime's services is used.
 */
public final class EmbeddedNetBeansLifecycle {
    private final ClassLoader _owner;
    private final ClassLoader _hostLoader;
    private ThreadGroup _runtimeThreadGroup;
    private final java.io.InputStream _systemIn = System.in;
    private final java.io.PrintStream _systemOut = System.out;
    private final java.io.PrintStream _systemErr = System.err;
    private final Map<Thread, ClassLoader> _previousThreads = new IdentityHashMap<>();
    private final Handler[] _rootHandlers = Logger.getLogger("").getHandlers();
    private final Level _rootLevel = Logger.getLogger("").getLevel();
    private final Thread.UncaughtExceptionHandler _exceptionHandler = Thread.getDefaultUncaughtExceptionHandler();
    private final ProxySelector _proxySelector = ProxySelector.getDefault();
    private final Authenticator _authenticator = Authenticator.getDefault();
    private final CookieHandler _cookieHandler = CookieHandler.getDefault();
    private final ResponseCache _responseCache = ResponseCache.getDefault();
    private final Object _urlFactory;
    private final Map<Object, Object> _uiDefaults;
    private final Object _awtContext;
    private final Map<Object, Object> _kitRegistries = new IdentityHashMap<>();
    private final Map<Object, Map<Object, Object>> _kitEntries = new IdentityHashMap<>();
    private final Object _kitLoaderKey;
    private final List<String> _problems = new ArrayList<>();
    private final Map<Logger, Filter> _originalFilters = new IdentityHashMap<>();
    private final Set<Filter> _shutdownFilters = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean _projectsSettled = true;

    public EmbeddedNetBeansLifecycle(ClassLoader owner) throws ReflectiveOperationException {
        _owner = owner;
        // AWT captures the creating thread's context loader in its VM-wide main
        // AppContext. Create that context with the stable host loader, before
        // NetBeans changes thread context loaders during module initialization.
        Thread current = Thread.currentThread();
        ClassLoader previous = current.getContextClassLoader();
        _hostLoader = previous;
        try {
            current.setContextClassLoader(ClassLoader.getSystemClassLoader());
            java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue();
            _uiDefaults = new java.util.HashMap<>(javax.swing.UIManager.getDefaults());
            Object context = null;
            try {
                context = Class.forName("sun.awt.AppContext").getMethod("getAppContext").invoke(null);
            } catch (ClassNotFoundException ignored) {
                // JDK 28 removed AppContext and made these registries static.
            }
            _awtContext = context;
            _kitLoaderKey = context == null ? "kitLoaderRegistry" : field(javax.swing.JEditorPane.class, "kitLoaderRegistryKey").get(null);
            for (String name : List.of("kitRegistry", "kitTypeRegistry", "kitLoaderRegistry")) {
                Object key = context == null ? name : field(javax.swing.JEditorPane.class, name + "Key").get(null);
                Object value = getKitRegistry(key);
                _kitRegistries.put(key, value);
                if (value instanceof Map<?, ?> map) {
                    _kitEntries.put(key, new java.util.HashMap<>(map));
                }
            }
            // The shared preferences dispatcher also inherits its creator's
            // ThreadGroup and context loader. Start it outside NetBeans' group.
            var preferences = java.util.prefs.Preferences.userRoot();
            java.util.prefs.PreferenceChangeListener listener = event -> {};
            preferences.addPreferenceChangeListener(listener);
            preferences.removePreferenceChangeListener(listener);
        } finally {
            current.setContextClassLoader(previous);
        }
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            _previousThreads.put(thread, thread.getContextClassLoader());
        }
        _urlFactory = field(URL.class, "factory").get(null);
        // Executor workers expose their owning ExecutorService only through an
        // internal field. Open it to this private runtime bridge, not the editor.
        var open = Module.class.getDeclaredMethod("implAddOpens", String.class, Module.class);
        open.setAccessible(true);
        open.invoke(Object.class.getModule(), "java.util.concurrent", getClass().getModule());
    }

    public void setThreadGroup(ThreadGroup group) {
        _runtimeThreadGroup = group;
    }

    public void prepareHost(ClassLoader bootLoader) throws Exception {
        ClassLoader modules = moduleLoader(bootLoader);
        // Its first use replaces System streams, even after bootstrap returns.
        // Initialize it once, then return ownership of the terminal to the host.
        Class<?> execution = Class.forName("org.netbeans.core.execution.ExecutionEngine", true, modules);
        execution.getMethod("getExecutionEngine").invoke(null);
        restoreStreams();
        restoreHostThreads();
    }

    private static ClassLoader moduleLoader(ClassLoader bootLoader) throws Exception {
        Class<?> main = Class.forName("org.netbeans.core.startup.Main", false, bootLoader);
        Object system = main.getMethod("getModuleSystem", boolean.class).invoke(null, false);
        if (system == null) {
            return bootLoader;
        }
        Object manager = system.getClass().getMethod("getManager").invoke(system);
        return (ClassLoader) manager.getClass().getMethod("getClassLoader").invoke(manager);
    }

    public void awaitProjectInitialization(ClassLoader bootLoader) {
        if (bootLoader == null) {
            return;
        }
        _projectsSettled = false;
        attempt("project initialization shutdown barrier", () -> {
            ClassLoader modules = moduleLoader(bootLoader);
            Class<?> server = Class.forName("org.netbeans.modules.java.lsp.server.protocol.Server$LanguageServerImpl", false, modules);
            var initializer = (java.util.concurrent.ExecutorService) field(server, "SERVER_INIT_RP").get(null);
            // LSP initialize can return before Maven project loading finishes.
            // Keep transport and modules available until that work has settled.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            initializer.submit(() -> {}).get(5, TimeUnit.SECONDS);
            Class<?> projects = Class.forName("org.netbeans.api.project.ui.OpenProjects", false, modules);
            Object instance = projects.getMethod("getDefault").invoke(null);
            var opening = (Future<?>) projects.getMethod("openProjects").invoke(instance);
            opening.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            _projectsSettled = true;
        });
    }

    public List<String> shutdown(ClassLoader bootLoader) {
        Thread current = Thread.currentThread();
        ClassLoader previous = current.getContextClassLoader();
        if (owns(previous)) {
            previous = _previousThreads.getOrDefault(current, ClassLoader.getSystemClassLoader());
        }
        if (bootLoader == null) {
            finishShutdown(previous);
            return List.copyOf(_problems);
        }
        List<AutoCloseable> cliSockets = new ArrayList<>();
        try {
            for (Thread thread : ownedThreads()) {
                if (thread.getClass().getName().equals("org.netbeans.CLIHandler$Server")) {
                    Object socket = field(thread.getClass(), "socket").get(thread);
                    if (socket instanceof AutoCloseable closeable) {
                        cliSockets.add(closeable);
                    }
                }
            }
            Class<?> main = Class.forName("org.netbeans.core.startup.Main", false, bootLoader);
            Object system = main.getMethod("getModuleSystem", boolean.class).invoke(null, false);
            ClassLoader modules = bootLoader;
            if (system != null) {
                Object manager = system.getClass().getMethod("getManager").invoke(system);
                modules = (ClassLoader) manager.getClass().getMethod("getClassLoader").invoke(manager);
            }
            current.setContextClassLoader(modules);
            if (system != null && _projectsSettled) {
                Object target = system;
                attempt("module shutdown", () -> {
                    var future = (Future<?>) target.getClass().getMethod("shutDownAsync", Runnable.class).invoke(target, (Runnable) () -> {});
                    if (!Boolean.TRUE.equals(future.get(5, TimeUnit.SECONDS))) {
                        _problems.add("A NetBeans module refused shutdown");
                    }
                });
            }
            ClassLoader moduleLoader = modules;
            attempt("file watcher shutdown", () -> call(moduleLoader, "org.netbeans.modules.masterfs.watcher.Watcher", "shutdown"));
            attempt("CLI shutdown", () -> call(_owner, "org.netbeans.CLIHandler", "stopServer"));
            for (AutoCloseable socket : cliSockets) {
                attempt("CLI socket close", socket::close);
            }
            attempt("cache flush", () -> {
                Class<?> stamps = Class.forName("org.netbeans.Stamps", false, _owner);
                Object cache = stamps.getMethod("getModulesJARs").invoke(null);
                stamps.getMethod("shutdown").invoke(cache);
            });
            attempt("parsing shutdown", () -> {
                Class<?> parser = Class.forName("org.netbeans.modules.parsing.impl.TaskProcessor", false, moduleLoader);
                stopProcessor(field(parser, "WORKER").get(null));
                stopProcessor(field(parser, "SAMPLING_RP").get(null));
            });
            attempt("jar filesystem scheduler shutdown", () -> {
                // JarFileSystem.finalize() posts delayed jar closes. Stop its
                // scheduler even when it has no live worker, otherwise a later
                // GC can resurrect threads in a runtime that already shut down.
                Class<?> files = Class.forName("org.openide.filesystems.JarFileSystem", false, bootLoader);
                stopProcessor(field(files, "req").get(null));
                files = Class.forName("org.openide.filesystems.JarFileSystem", false, moduleLoader);
                stopProcessor(field(files, "req").get(null));
            });
        } catch (Exception e) {
            _problems.add("Platform cleanup: " + e);
        } finally {
            finishShutdown(previous);
        }
        return List.copyOf(_problems);
    }

    private void finishShutdown(ClassLoader previous) {
        attempt("logging shutdown", this::restoreLogging);
        stopThreads();
        attempt("global registrations", this::restoreGlobals);
        if (_problems.isEmpty() && ownedThreads().isEmpty() && _owner instanceof java.net.URLClassLoader loader) {
            // Closing a NetBeans-backed jar connection can itself schedule a
            // JarFileSystem worker. Do this before the final thread drain.
            attempt("runtime loader close", loader::close);
        }
        // Removing listeners and registry entries can enqueue final cleanup work.
        stopThreads();
        for (Thread thread : ownedThreads()) {
            _problems.add("Platform thread still running: " + thread.getName());
        }
        _originalFilters.forEach((logger, filter) -> logger.setFilter(owned(filter) ? null : filter));
        _originalFilters.clear();
        _shutdownFilters.clear();
        Thread.currentThread().setContextClassLoader(previous);
    }

    private void stopThreads() {
        attempt("platform thread shutdown", () -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            long quietSince = 0;
            while (System.nanoTime() < deadline) {
                List<Thread> threads = ownedThreads();
                if (threads.isEmpty()) {
                    if (quietSince == 0) {
                        quietSince = System.nanoTime();
                    } else if (System.nanoTime() - quietSince >= TimeUnit.MILLISECONDS.toNanos(100)) {
                        break;
                    }
                    Thread.sleep(25);
                    continue;
                }
                quietSince = 0;
                for (Thread thread : threads) {
                    attempt("service shutdown: " + thread.getClass().getName(), () -> signalService(thread));
                    attempt("executor shutdown", () -> stopExecutor(thread));
                    thread.interrupt();
                }
                for (Thread thread : threads) {
                    thread.join(25);
                }
            }
        });
    }

    public void beginShutdown() {
        var names = java.util.Collections.list(LogManager.getLogManager().getLoggerNames());
        names.add("org.openide.util.Exceptions");
        for (String name : names) {
            if (!name.startsWith("org.openide.") && !name.startsWith("org.netbeans.") && !name.startsWith("org.eclipse.lsp4j.")) {
                continue;
            }
            Logger logger = Logger.getLogger(name);
            if (_originalFilters.containsKey(logger)) {
                continue;
            }
            Filter previous = logger.getFilter();
            _originalFilters.put(logger, previous);
            Filter filter = record -> {
                boolean closingThread = owned(Thread.currentThread()) || owns(Thread.currentThread().getContextClassLoader());
                if (closingThread && expectedClose(record.getThrown())) {
                    return false;
                }
                return previous == null || previous.isLoggable(record);
            };
            _shutdownFilters.add(filter);
            logger.setFilter(filter);
        }
    }

    private static boolean expectedClose(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException || cause instanceof java.nio.channels.ClosedChannelException
                    || cause instanceof java.net.SocketException || cause instanceof java.util.concurrent.CancellationException
                    || cause instanceof java.util.concurrent.RejectedExecutionException) {
                return true;
            }
        }
        return false;
    }

    private static void signalService(Thread thread) throws Exception {
        Class<?> type = thread.getClass();
        switch (type.getName()) {
            case "org.netbeans.CLIHandler$Server" -> {
                Object socket = field(type, "socket").get(thread);
                var stop = type.getDeclaredMethod("stopServer");
                stop.setAccessible(true);
                stop.invoke(thread);
                if (socket instanceof AutoCloseable closeable) {
                    closeable.close();
                }
            }
            case "org.openide.util.RequestProcessor$Processor" -> {
                Object task = field(type, "todo").get(thread);
                if (task != null) {
                    stopProcessor(field(task.getClass(), "this$0").get(task));
                }
                stopProcessor(field(type, "source").get(thread));
                Class<?> processor = type.getEnclosingClass();
                stopProcessor(field(processor, "DEFAULT").get(null));
                stopProcessor(field(processor, "UNLIMITED").get(null));
            }
            case "org.openide.util.RequestProcessor$TickTac" -> {
                synchronized (type) {
                    ((Collection<?>) field(type, "queue").get(thread)).clear();
                    field(type, "TICK").set(null, null);
                    type.notifyAll();
                }
            }
            case "org.openide.util.lookup.implspi.ActiveQueue$Daemon" -> {
                Class<?> queue = Class.forName("org.openide.util.lookup.implspi.ActiveQueue", false, type.getClassLoader());
                synchronized (type) {
                    // obtainQueue() returning null is the daemon's cooperative exit.
                    field(queue, "activeReferenceQueue").set(null, null);
                }
            }
            case "org.eclipse.osgi.framework.eventmgr.EventManager$EventThread" -> {
                var close = type.getDeclaredMethod("close");
                close.setAccessible(true);
                close.invoke(thread);
            }
            default -> {
            }
        }
    }

    private static void stopExecutor(Thread thread) throws Exception {
        Object holder = field(Thread.class, "holder").get(thread);
        if (holder == null) {
            return;
        }
        Object task = field(holder.getClass(), "task").get(holder);
        if (task != null && task.getClass().getName().equals("java.util.concurrent.ThreadPoolExecutor$Worker")) {
            var executor = (java.util.concurrent.ExecutorService) field(task.getClass(), "this$0").get(task);
            executor.shutdownNow();
        }
    }

    private void restoreGlobals() throws Exception {
        Set<Object> ownedMimeTypes = new java.util.HashSet<>();
        Object loaderRegistry = getKitRegistry(_kitLoaderKey);
        if (loaderRegistry instanceof Map<?, ?> map) {
            map.forEach((mime, loader) -> {
                if (ownedValue(loader)) {
                    ownedMimeTypes.add(mime);
                }
            });
        }
        for (var previous : _kitRegistries.entrySet()) {
            Object key = previous.getKey();
            Object value = getKitRegistry(key);
            if (owned(value)) {
                if (_awtContext == null) {
                    _problems.add("Unexpected NetBeans replacement of the static Swing registry: " + key);
                    continue;
                }
                Class<?> appContext = _awtContext.getClass();
                if (previous.getValue() == null) {
                    appContext.getMethod("remove", Object.class).invoke(_awtContext, key);
                } else {
                    appContext.getMethod("put", Object.class, Object.class).invoke(_awtContext, key, previous.getValue());
                }
                value = previous.getValue();
            }
            if (value instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<Object, Object> registry = (Map<Object, Object>) map;
                var entries = _kitEntries.getOrDefault(key, Map.of());
                for (var entry : List.copyOf(registry.entrySet())) {
                    if (ownedValue(entry.getKey()) || ownedValue(entry.getValue()) || ownedMimeTypes.contains(entry.getKey())) {
                        if (entries.containsKey(entry.getKey())) {
                            registry.put(entry.getKey(), entries.get(entry.getKey()));
                        } else {
                            registry.remove(entry.getKey());
                        }
                    }
                }
            }
        }
        var defaults = javax.swing.UIManager.getDefaults();
        for (var entry : List.copyOf(defaults.entrySet())) {
            if (ownedValue(entry.getValue())) {
                defaults.put(entry.getKey(), _uiDefaults.get(entry.getKey()));
            }
        }
        for (var listener : javax.swing.UIManager.getPropertyChangeListeners()) {
            if (owned(listener)) {
                javax.swing.UIManager.removePropertyChangeListener(listener);
            }
        }
        restoreStreams();
        restoreHostThreads();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (sharedJdkThread(thread) && owns(thread.getContextClassLoader())) {
                thread.setContextClassLoader(ClassLoader.getSystemClassLoader());
            }
        }
        restoreLogging();
        if (owned(Thread.getDefaultUncaughtExceptionHandler())) {
            Thread.setDefaultUncaughtExceptionHandler(_exceptionHandler);
        }
        if (owned(ProxySelector.getDefault())) {
            ProxySelector.setDefault(_proxySelector);
        }
        if (owned(Authenticator.getDefault())) {
            Authenticator.setDefault(_authenticator);
        }
        if (owned(CookieHandler.getDefault())) {
            CookieHandler.setDefault(_cookieHandler);
        }
        if (owned(ResponseCache.getDefault())) {
            ResponseCache.setDefault(_responseCache);
        }
        synchronized (URL.class) {
            Field factory = field(URL.class, "factory");
            if (owned(factory.get(null))) {
                factory.set(null, _urlFactory);
            }
            Map<?, ?> handlers = (Map<?, ?>) field(URL.class, "handlers").get(null);
            handlers.values().removeIf(this::owned);
        }
        Class<?> hooksClass = Class.forName("java.lang.ApplicationShutdownHooks");
        synchronized (hooksClass) {
            Map<?, ?> hooks = (Map<?, ?>) field(hooksClass, "hooks").get(null);
            if (hooks != null) {
                for (Object hook : List.copyOf(hooks.keySet())) {
                    Thread thread = (Thread) hook;
                    if (owned(thread) || ownsGroup(thread.getThreadGroup())) {
                        Runtime.getRuntime().removeShutdownHook(thread);
                    } else if (owns(thread.getContextClassLoader())) {
                        thread.setContextClassLoader(_hostLoader);
                    }
                }
            }
        }
    }

    private Object getKitRegistry(Object key) throws ReflectiveOperationException {
        return _awtContext == null ? field(javax.swing.JEditorPane.class, (String) key).get(null)
                : _awtContext.getClass().getMethod("get", Object.class).invoke(_awtContext, key);
    }

    private void restoreStreams() {
        if (owned(System.in)) {
            System.setIn(_systemIn);
        }
        if (owned(System.out)) {
            System.setOut(_systemOut);
        }
        if (owned(System.err)) {
            System.setErr(_systemErr);
        }
    }

    public void restoreHostThreads() {
        for (var entry : _previousThreads.entrySet()) {
            Thread thread = entry.getKey();
            if (owns(thread.getContextClassLoader())) {
                thread.setContextClassLoader(entry.getValue());
            }
        }
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (!_previousThreads.containsKey(thread) && !owned(thread) && !ownsGroup(thread.getThreadGroup())
                    && owns(thread.getContextClassLoader())) {
                thread.setContextClassLoader(_hostLoader);
            }
        }
    }

    private void restoreLogging() {
        var manager = LogManager.getLogManager();
        for (String name : java.util.Collections.list(manager.getLoggerNames())) {
            Logger logger = manager.getLogger(name);
            if (logger == null) {
                continue;
            }
            for (Handler handler : logger.getHandlers()) {
                if (owns(handler.getClass().getClassLoader())) {
                    logger.removeHandler(handler);
                    handler.close();
                }
            }
            if (logger.getFilter() != null && !_shutdownFilters.contains(logger.getFilter())
                    && owns(logger.getFilter().getClass().getClassLoader())) {
                logger.setFilter(null);
            }
        }
        Logger root = Logger.getLogger("");
        for (Handler handler : _rootHandlers) {
            if (!List.of(root.getHandlers()).contains(handler)) {
                root.addHandler(handler);
            }
        }
        root.setLevel(_rootLevel);
    }

    private boolean owned(Object value) {
        return value != null && owns(value.getClass().getClassLoader());
    }

    private boolean ownedValue(Object value) {
        return owned(value) || value instanceof ClassLoader loader && owns(loader)
                || value instanceof Class<?> type && owns(type.getClassLoader());
    }

    private boolean owns(ClassLoader loader) {
        Set<ClassLoader> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        while (loader != null && seen.add(loader)) {
            if (loader == _owner) {
                return true;
            }
            ClassLoader defining = loader.getClass().getClassLoader();
            if (defining != null && defining != loader && owns(defining)) {
                return true;
            }
            loader = loader.getParent();
        }
        return false;
    }

    private List<Thread> ownedThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread != Thread.currentThread())
                .filter(thread -> !_previousThreads.containsKey(thread))
                .filter(thread -> !sharedJdkThread(thread))
                .filter(thread -> owned(thread) || ownsGroup(thread.getThreadGroup())).toList();
    }

    private boolean ownsGroup(ThreadGroup group) {
        for (ThreadGroup current = group; current != null; current = current.getParent()) {
            if (current == _runtimeThreadGroup || owned(current)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sharedJdkThread(Thread thread) {
        String type = thread.getClass().getName();
        String name = thread.getName();
        return type.startsWith("java.lang.ref.") || type.startsWith("jdk.internal.ref.")
                || type.startsWith("java.awt.") || name.startsWith("AWT-")
                || name.startsWith("ForkJoinPool.commonPool-")
                || name.equals("Reference Handler") || name.equals("Finalizer")
                || name.equals("Signal Dispatcher") || name.equals("Notification Thread");
    }

    private static void stopProcessor(Object processor) throws Exception {
        if (processor != null) {
            Class<?> type = processor.getClass();
            Object lock = field(type, "processorLock").get(processor);
            List<Thread> threads;
            synchronized (lock) {
                field(type, "stopped").setBoolean(processor, true);
                field(type, "finishAwaitingTasks").setBoolean(processor, false);
                ((Collection<?>) field(type, "queue").get(processor)).clear();
                threads = ((Collection<?>) field(type, "processors").get(processor)).stream().map(Thread.class::cast).toList();
            }
            threads.forEach(Thread::interrupt);
        }
    }

    private static void call(ClassLoader loader, String type, String method) throws Exception {
        Class.forName(type, false, loader).getMethod(method).invoke(null);
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private void attempt(String operation, Action action) {
        try {
            action.run();
        } catch (Exception e) {
            Throwable cause = e;
            while (cause instanceof java.lang.reflect.InvocationTargetException && cause.getCause() != null) {
                cause = cause.getCause();
            }
            _problems.add(operation + ": " + cause);
        }
    }

    @FunctionalInterface
    private interface Action {
        void run() throws Exception;
    }
}
