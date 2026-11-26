package org.fisk.swim.lsp.java;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.lang.ref.WeakReference;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.eclipse.lsp4j.ApplyWorkspaceEditParams;
import org.eclipse.lsp4j.ApplyWorkspaceEditResponse;
import org.eclipse.lsp4j.ClientCapabilities;
import org.eclipse.lsp4j.ConfigurationParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.ProgressParams;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.RegistrationParams;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensCapabilities;
import org.eclipse.lsp4j.SemanticTokensClientCapabilitiesRequests;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentClientCapabilities;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TokenFormat;
import org.eclipse.lsp4j.UnregistrationParams;
import org.eclipse.lsp4j.WorkDoneProgressCreateParams;
import org.eclipse.lsp4j.WorkspaceClientCapabilities;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.fisk.swim.lsp.shared.AsyncLspRequestQueue;
import org.fisk.swim.lsp.shared.LspDocumentChangeBatcher;
import org.fisk.swim.text.Buffer;
import org.fisk.swim.text.BufferContext;
import org.fisk.swim.ui.Rect;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class EmbeddedOracleModuleLayerLspProviderIT {
    @TempDir
    Path tempDir;

    @Test
    @Timeout(45)
    void embeddedProviderInitializesAgainstTempProject() throws Exception {
        Path extensionPath = EmbeddedOracleModuleLayerLspProvider.resolveOracleExtensionPath();
        var provider = new EmbeddedOracleModuleLayerLspProvider(extensionPath);
        Assumptions.assumeTrue(provider.isAvailable(), "Oracle Java extension payload not available");

        Path project = tempDir.resolve("demo");
        Path workspace = workspace("temp-project");
        Files.createDirectories(project.resolve("src/main/java/demo"));
        Files.writeString(project.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>demo</groupId>
                  <artifactId>demo</artifactId>
                  <version>1.0</version>
                </project>
                """);
        Files.writeString(project.resolve("src/main/java/demo/Main.java"), """
                package demo;
                class Main {}
                """);

        var session = provider.start(
                project,
                workspace,
                new SilentLanguageClient(project),
                basicCapabilities(),
                initializationOptions(),
                30);
        try {
            assertNotNull(session.server());
            assertNotNull(session.capabilities());
            assertTrue(session.description().contains("embedded"));
            assertNotNull(session.capabilities().getSemanticTokensProvider(),
                    "Expected embedded provider to advertise semantic tokens");
        } finally {
            session.closeable().close();
        }

        Path messagesLog = workspace.resolve("userdir").resolve("var").resolve("log").resolve("messages.log");
        assertTrue(Files.isRegularFile(messagesLog), "Expected NetBeans workspace log at " + messagesLog);
        String logText = Files.readString(messagesLog);
        assertTrue(!logText.contains("ClassNotFoundException: org.netbeans.api.maven.MavenActions"),
                () -> "Embedded provider left Maven project support half-initialized.\n" + logText);
        assertTrue(!logText.contains("ClassNotFoundException: maven.actions.override"),
                () -> "Embedded provider failed loading Maven layer entries.\n" + logText);
        assertTrue(!logText.contains("ClassNotFoundException: org.netbeans.NbExit"),
                () -> "Embedded provider closed the NetBeans classloader during shutdown.\n" + logText);
    }

    @Test
    @Timeout(90)
    void embeddedRuntimeClassLoaderIsCollectibleAfterShutdown() throws Exception {
        var reference = startAndCloseRuntime();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!reference.refersTo(null) && System.nanoTime() < deadline) {
            System.gc();
            // ObjectStreamClass drains its soft-reference queues lazily on the
            // next serialization, as happens when the next runtime writes caches.
            try (var stream = new java.io.ObjectOutputStream(java.io.OutputStream.nullOutputStream())) {
                stream.writeObject(new java.util.ArrayList<>());
            }
            Thread.sleep(100);
        }
        assertTrue(reference.refersTo(null), "Closed NetBeans runtime still has a GC root");
    }

    private WeakReference<ClassLoader> startAndCloseRuntime() throws Exception {
        return startAndCloseRuntime(workspace("collectible"));
    }

    private WeakReference<ClassLoader> startAndCloseRuntime(Path workspace) throws Exception {
        var provider = new EmbeddedOracleModuleLayerLspProvider(
                EmbeddedOracleModuleLayerLspProvider.resolveOracleExtensionPath());
        Assumptions.assumeTrue(provider.isAvailable());
        Path project = tempDir.resolve("collectible-project");
        Files.createDirectories(project);
        Files.writeString(project.resolve("Example.java"), "class Example {}\n");
        var hostOut = System.out;
        var hostErr = System.err;
        var session = provider.start(project, workspace, new SilentLanguageClient(project),
                basicCapabilities(), initializationOptions(), 30);
        var reference = provider.runtimeReference();
        try {
            org.junit.jupiter.api.Assertions.assertSame(hostOut, System.out);
            org.junit.jupiter.api.Assertions.assertSame(hostErr, System.err);
            assertFalse(reference.refersTo(null));
        } finally {
            session.closeable().close();
        }
        org.junit.jupiter.api.Assertions.assertSame(hostOut, System.out);
        org.junit.jupiter.api.Assertions.assertSame(hostErr, System.err);
        assertTrue(provider.cleanupProblems().isEmpty(), () -> "Platform cleanup: " + provider.cleanupProblems());
        return reference;
    }

    @Test
    @Timeout(120)
    void repeatedEmbeddedReloadsReleaseLoadersAndPreserveHostState() throws Exception {
        Path workspace = workspace("repeated-embedded");
        Path marker = workspace.resolve("cache-marker");
        var done = new java.util.concurrent.CountDownLatch(1);
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        ClassLoader hostLoader = Thread.currentThread().getContextClassLoader();
        var sentinel = new Thread(() -> {
            try {
                done.await();
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        }, "synthetic-editor-worker");
        sentinel.start();
        var references = new java.util.ArrayList<WeakReference<ClassLoader>>();
        try {
            for (int reload = 0; reload < 3; reload++) {
                references.add(startAndCloseRuntime(workspace));
                if (reload > 0) {
                    assertTrue(Files.exists(marker), "Reload discarded cached workspace data");
                }
                Files.writeString(marker, "Synthetic cache marker");
                assertTrue(sentinel.isAlive(), "NetBeans cleanup stopped an editor worker");
                assertFalse(interrupted.get());
                org.junit.jupiter.api.Assertions.assertSame(hostLoader, sentinel.getContextClassLoader());
                org.junit.jupiter.api.Assertions.assertSame(hostLoader, Thread.currentThread().getContextClassLoader());
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (references.stream().anyMatch(reference -> !reference.refersTo(null)) && System.nanoTime() < deadline) {
                System.gc();
                try (var stream = new java.io.ObjectOutputStream(java.io.OutputStream.nullOutputStream())) {
                    stream.writeObject(new java.util.ArrayList<>());
                }
                Thread.sleep(100);
            }
            assertTrue(references.stream().allMatch(reference -> reference.refersTo(null)), "Reload retained an embedded NetBeans loader");
        } finally {
            done.countDown();
            sentinel.join(1000);
        }
    }

    @Test
    @Timeout(60)
    void embeddedProviderInitializesAgainstRealSwimCoreModule() throws Exception {
        Path extensionPath = EmbeddedOracleModuleLayerLspProvider.resolveOracleExtensionPath();
        var provider = new EmbeddedOracleModuleLayerLspProvider(extensionPath);
        Assumptions.assumeTrue(provider.isAvailable(), "Oracle Java extension payload not available");

        Path project = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        Assumptions.assumeTrue(Files.isRegularFile(project.resolve("pom.xml")),
                "Expected to run from the swim-core module directory");

        Path workspace = workspace("swim-core");

        var session = provider.start(
                project,
                workspace,
                new SilentLanguageClient(project),
                basicCapabilities(),
                initializationOptions(),
                30);
        try {
            assertNotNull(session.server());
            assertNotNull(session.capabilities());
            assertTrue(session.description().contains("embedded"));
            assertNotNull(session.capabilities().getSemanticTokensProvider(),
                    "Expected embedded provider to advertise semantic tokens for the real swim-core module");
        } finally {
            session.closeable().close();
        }

        Path messagesLog = workspace.resolve("userdir").resolve("var").resolve("log").resolve("messages.log");
        assertTrue(Files.isRegularFile(messagesLog), "Expected NetBeans workspace log at " + messagesLog);
        String logText = Files.readString(messagesLog);
        assertTrue(!logText.contains("ClassNotFoundException: org.netbeans.api.maven.MavenActions"),
                () -> "Embedded provider left SWIM's Maven module support half-initialized.\n" + logText);
        assertTrue(!logText.contains("ClassNotFoundException: maven.actions.override"),
                () -> "Embedded provider failed loading SWIM Maven layer entries.\n" + logText);
        assertTrue(!logText.contains("ClassNotFoundException: org.netbeans.NbExit"),
                () -> "Embedded provider closed the NetBeans classloader during shutdown.\n" + logText);
    }

    @Test
    @Timeout(60)
    void sessionShutdownReleasesNetBeansRuntimeThreads() throws Exception {
        var provider = new EmbeddedOracleModuleLayerLspProvider(
                EmbeddedOracleModuleLayerLspProvider.resolveOracleExtensionPath());
        Assumptions.assumeTrue(provider.isAvailable(), "Oracle Java extension payload not available");
        Path project = tempDir.resolve("shutdown-project");
        Files.createDirectories(project);
        Files.writeString(project.resolve("Example.java"), "class Example {}\n");
        Set<Thread> previousThreads = Set.copyOf(Thread.getAllStackTraces().keySet());
        var session = provider.start(project, workspace("shutdown"), new SilentLanguageClient(project),
                basicCapabilities(), initializationOptions(), 30);
        ClassLoader runtimeLoader = provider.runtimeReference().get();
        session.closeable().close();

        assertTrue(provider.cleanupProblems().isEmpty(), () -> "Platform cleanup: " + provider.cleanupProblems());

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        List<String> retained;
        do {
            retained = Thread.getAllStackTraces().entrySet().stream()
                    .filter(entry -> !previousThreads.contains(entry.getKey()))
                    .filter(entry -> java.util.Arrays.stream(entry.getValue()).anyMatch(frame ->
                            frame.getClassName().startsWith("org.netbeans.")
                                    || frame.getClassName().startsWith("org.openide.")))
                    .map(entry -> entry.getKey().getName() + " [loader=" + entry.getKey().getClass().getClassLoader()
                            + ", context=" + entry.getKey().getContextClassLoader() + "]").sorted().toList();
            if (retained.isEmpty()) {
                break;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertTrue(retained.isEmpty(), "Closed Java server retained platform threads: " + retained + "; runtime=" + runtimeLoader);
    }

    @Test
    @Timeout(90)
    void embeddedProviderServesSemanticTokensForRealSwimRuntimeFile() throws Exception {
        Path extensionPath = EmbeddedOracleModuleLayerLspProvider.resolveOracleExtensionPath();
        var provider = new EmbeddedOracleModuleLayerLspProvider(extensionPath);
        Assumptions.assumeTrue(provider.isAvailable(), "Oracle Java extension payload not available");

        Path project = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        Path javaFile = project.resolve("src/main/java/org/fisk/swim/SwimRuntime.java");
        Assumptions.assumeTrue(Files.isRegularFile(project.resolve("pom.xml")),
                "Expected to run from the swim-core module directory");
        Assumptions.assumeTrue(Files.isRegularFile(javaFile),
                "Expected SwimRuntime.java in the swim-core sources");

        Path workspace = workspace("swim-core-semantic");

        var session = provider.start(
                project,
                workspace,
                new SilentLanguageClient(project),
                basicCapabilities(),
                initializationOptions(),
                30);
        try {
            var textDocumentService = session.server().getTextDocumentService();
            String text = Files.readString(javaFile);
            var item = new TextDocumentItem(javaFile.toUri().toString(), "java", 1, text);
            textDocumentService.didOpen(new DidOpenTextDocumentParams(item));

            SemanticTokens tokens = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline) {
                tokens = textDocumentService.semanticTokensFull(
                        new SemanticTokensParams(new TextDocumentIdentifier(item.getUri())))
                        .get(10, TimeUnit.SECONDS);
                if (tokens != null && tokens.getData() != null && !tokens.getData().isEmpty()) {
                    break;
                }
                Thread.sleep(250);
            }

            assertNotNull(tokens, "Expected semantic tokens response");
            assertNotNull(tokens.getData(), "Expected semantic token payload");
            assertTrue(!tokens.getData().isEmpty(), "Expected non-empty semantic tokens for SwimRuntime.java");
        } finally {
            session.closeable().close();
        }
    }

    @Test
    @Timeout(90)
    void embeddedClientKeepsDocumentValidAcrossExternalReplacements() throws Exception {
        var provider = new EmbeddedOracleModuleLayerLspProvider(
                EmbeddedOracleModuleLayerLspProvider.resolveOracleExtensionPath());
        Assumptions.assumeTrue(provider.isAvailable(), "Oracle Java extension payload not available");
        Path project = tempDir.resolve("replacement-project");
        Path file = project.resolve("src/main/java/demo/Example.java");
        Files.createDirectories(file.getParent());
        Files.writeString(project.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>demo</groupId><artifactId>replacement</artifactId><version>1</version>
                </project>
                """);
        Files.writeString(file, "package demo;\nclass Example { int field0; }\n");
        var failures = new CopyOnWriteArrayList<Throwable>();
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getThrown() != null && record.getMessage() != null
                        && record.getMessage().startsWith("Notification threw an exception")) {
                    failures.add(record.getThrown());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        var logger = Logger.getLogger("org.eclipse.lsp4j.jsonrpc.RemoteEndpoint");
        logger.addHandler(handler);
        var client = new JavaLSPClient(provider);
        setField(client, JavaLSPClient.class, "_swimHomePath", tempDir.resolve("swim-home"));
        try {
            client.startServer(project);
            client.ensureInit();
            var context = new BufferContext(Rect.create(0, 0, 80, 20), file);
            setField(context.getBuffer(), Buffer.class, "_languageMode", client);
            client.didOpen(context);
            assertTrue(documentSymbols(client, context).toString().contains("field0"));

            for (int revision = 1; revision <= 6; revision++) {
                context.getBuffer().insert("// pending edit \uD83D\uDE00\n");
                context.getBuffer().replaceContentsFromExternal(
                        "package demo;\nclass Example {\n  int field" + revision + ";\n}\n");
                context.getBuffer().insert("// after replacement\n");
                assertTrue(documentSymbols(client, context).toString().contains("field" + revision),
                        "Expected symbols from the latest replacement");
            }
            context.getBuffer().replaceContentsFromExternal("");
            context.getBuffer().insert("package demo; class Example { int finalField; }");
            assertTrue(documentSymbols(client, context).toString().contains("finalField"));
            assertTrue(failures.isEmpty(), () -> "NetBeans rejected a document notification: " + failures);
            context.getBuffer().close();
        } finally {
            client.shutdown();
            logger.removeHandler(handler);
        }
    }

    private static List<Either<SymbolInformation, DocumentSymbol>> documentSymbols(
            JavaLSPClient client, BufferContext context) throws Exception {
        var result = new CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>>();
        var queue = (AsyncLspRequestQueue) getField(client, "_lspRequestQueue");
        var batcher = (LspDocumentChangeBatcher) getField(client, "_documentChangeBatcher");
        queue.execute("replacement test document symbols", () -> {
            try {
                batcher.flush(context.getBuffer().getURI().toString());
                result.complete(client.getServer().getTextDocumentService().documentSymbol(
                        new DocumentSymbolParams(context.getBuffer().getTextDocumentID())).get(15, TimeUnit.SECONDS));
            } catch (Exception e) {
                result.completeExceptionally(e);
            }
        });
        return result.get(20, TimeUnit.SECONDS);
    }

    private static Object getField(Object target, String name) throws Exception {
        var field = JavaLSPClient.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, Class<?> type, String name, Object value) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    void staleWorkspaceDetectionRecognizesRecoverableMavenBootstrapFailure() throws Exception {
        Path workspace = tempDir.resolve("stale-workspace");
        Path log = workspace.resolve("userdir").resolve("var").resolve("log").resolve("messages.log");
        Files.createDirectories(log.getParent());
        Files.writeString(log, """
                java.lang.ClassNotFoundException: org.netbeans.api.maven.MavenActions
                java.lang.ClassNotFoundException: maven.actions.override
                """);

        var failure = new java.util.concurrent.ExecutionException(
                new IllegalStateException("Embedded NetBeans bootstrap exited with code -255"));

        assertTrue(EmbeddedOracleModuleLayerLspProvider.shouldResetWorkspace(workspace, failure));
    }

    @Test
    void staleWorkspaceDetectionRecognizesRecoverableLuceneIndexCorruption() throws Exception {
        Path workspace = tempDir.resolve("stale-lucene-workspace");
        Path log = workspace.resolve("userdir").resolve("var").resolve("log").resolve("messages.log");
        Files.createDirectories(log.getParent());
        Files.writeString(log, """
                Caused: org.apache.lucene.index.CorruptIndexException: doc counts differ for segment _3:
                fieldsReader shows 3 but segmentInfo shows 245
                """);

        assertTrue(EmbeddedOracleModuleLayerLspProvider.shouldResetWorkspace(workspace, null));
    }

    private static ClientCapabilities basicCapabilities() {
        var workspace = new WorkspaceClientCapabilities();
        workspace.setApplyEdit(true);
        workspace.setConfiguration(true);
        var textDocument = new TextDocumentClientCapabilities();
        var semanticTokens = new SemanticTokensCapabilities();
        var requests = new SemanticTokensClientCapabilitiesRequests();
        requests.setFull(true);
        requests.setRange(false);
        semanticTokens.setRequests(requests);
        semanticTokens.setFormats(List.of(TokenFormat.Relative));
        semanticTokens.setTokenTypes(List.of(
                "namespace", "type", "class", "enum", "interface", "struct", "typeParameter",
                "parameter", "variable", "property", "enumMember", "event", "function", "method",
                "macro", "keyword", "modifier", "comment", "string", "number", "regexp", "operator", "decorator"));
        semanticTokens.setTokenModifiers(List.of(
                "declaration", "definition", "readonly", "static", "deprecated",
                "abstract", "async", "modification", "documentation", "defaultLibrary"));
        semanticTokens.setMultilineTokenSupport(false);
        semanticTokens.setOverlappingTokenSupport(false);
        semanticTokens.setAugmentsSyntaxTokens(true);
        textDocument.setSemanticTokens(semanticTokens);
        return new ClientCapabilities(workspace, textDocument, null);
    }

    private Path workspace(String name) throws Exception {
        Path workspace = Path.of("target", "embedded-lsp-it",
                name + "-" + tempDir.getFileName()).toAbsolutePath().normalize();
        deleteRecursively(workspace);
        Files.createDirectories(workspace);
        return workspace;
    }

    private static void deleteRecursively(Path path) throws Exception {
        if (!Files.exists(path)) {
            return;
        }
        try (var walk = Files.walk(path)) {
            walk.sorted(Comparator.reverseOrder()).forEach(entry -> {
                try {
                    Files.deleteIfExists(entry);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    private static Object initializationOptions() {
        return java.util.Map.of(
                "nbcodeCapabilities", java.util.Map.of(
                        "statusBarMessageSupport", false,
                        "testResultsSupport", false,
                        "showHtmlPageSupport", false,
                        "wantsJavaSupport", true,
                        "wantsGroovySupport", false,
                        "wantsTelemetryEnabled", false,
                        "wantsNotebookSupport", false));
    }

    private static final class SilentLanguageClient implements LanguageClient {
        private final Path _project;

        private SilentLanguageClient(Path project) {
            _project = project;
        }

        @Override
        public void telemetryEvent(Object object) {
        }

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
        }

        @Override
        public void showMessage(MessageParams message) {
        }

        @Override
        public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams requestParams) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void logMessage(MessageParams message) {
        }

        @Override
        public CompletableFuture<List<WorkspaceFolder>> workspaceFolders() {
            return CompletableFuture.completedFuture(List.of(new WorkspaceFolder(
                    _project.toUri().toString(),
                    _project.getFileName().toString())));
        }

        @Override
        public CompletableFuture<List<Object>> configuration(ConfigurationParams configurationParams) {
            return CompletableFuture.completedFuture(List.of());
        }

        @Override
        public CompletableFuture<ApplyWorkspaceEditResponse> applyEdit(ApplyWorkspaceEditParams params) {
            return CompletableFuture.completedFuture(new ApplyWorkspaceEditResponse(false));
        }

        @Override
        public CompletableFuture<Void> registerCapability(RegistrationParams params) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unregisterCapability(UnregistrationParams params) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> createProgress(WorkDoneProgressCreateParams params) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void notifyProgress(ProgressParams params) {
        }
    }
}
