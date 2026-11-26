package org.fisk.swim.lsp.java;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.net.SocketException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.lsp4j.ClientCapabilities;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;
import org.fisk.swim.lsp.DiagnosticService;
import org.fisk.swim.lsp.shared.AsyncLspRequestQueue;
import org.fisk.swim.text.Buffer;
import org.fisk.swim.text.BufferContext;
import org.fisk.swim.ui.Rect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(15)
class JavaLspDocumentLifecycleTest {
    @TempDir
    Path tempDir;

    @Test
    void closingAnalysisLeasePreservesEditorTextAndDiagnostics() throws Exception {
        var provider = new RecordingProvider();
        var client = client(provider);
        try {
            start(client);
            var editor = open(client);
            editor.getBuffer().insert("// unsaved\n");
            client.didSave(editor); // Flush the incremental change before inspecting the server mirror.
            drain(client);
            var analysis = open(client);
            String uri = editor.getBuffer().getURI().toString();
            DiagnosticService.getInstance().publish("java-lsp", uri, editor.getBuffer().getPath(),
                    List.of(new Diagnostic(new Range(new Position(1, 0), new Position(1, 5)), "Synthetic diagnostic")));

            client.didClose(analysis);
            drain(client);

            assertEquals(List.of("open"), provider.events);
            assertEquals(editor.getBuffer().getString(), provider.text);
            assertEquals(1, DiagnosticService.getInstance().diagnosticsFor(editor).size());

            client.didClose(editor);
            drain(client);
            assertEquals(List.of("open", "close"), provider.events);
            assertTrue(DiagnosticService.getInstance().diagnosticsFor(editor).isEmpty());
        } finally {
            client.shutdown();
        }
    }

    @Test
    void closingEditorKeepsDocumentUntilLastAnalysisLeaseCloses() throws Exception {
        var provider = new RecordingProvider();
        var client = client(provider);
        try {
            start(client);
            var editor = open(client);
            var analysis = open(client);
            client.didClose(editor);
            drain(client);
            assertEquals(List.of("open"), provider.events);

            client.didClose(analysis);
            drain(client);
            assertEquals(List.of("open", "close"), provider.events);
        } finally {
            client.shutdown();
        }
    }

    @Test
    void repeatedCallbacksAreIdempotentAndReopenStaysOrdered() throws Exception {
        var provider = new RecordingProvider();
        var client = client(provider);
        try {
            start(client);
            var context = open(client);
            client.didOpen(context);
            client.didClose(context);
            client.didClose(context);
            client.didOpen(context);
            drain(client);

            assertEquals(List.of("open", "close", "open"), provider.events);
            assertEquals(List.of(), provider.protocolErrors);
        } finally {
            client.shutdown();
        }
    }

    @Test
    void startupAndRecoveryRestoreOneCurrentSnapshotPerUri() throws Exception {
        var provider = new RecordingProvider();
        var client = client(provider);
        try {
            var editor = open(client);
            editor.getBuffer().insert("// unsaved\n");
            open(client);
            start(client);
            drain(client);
            assertEquals(List.of("open"), provider.events);
            assertEquals(editor.getBuffer().getString(), provider.opened.getFirst().getText());
            assertEquals(editor.getBuffer().getVersion(), provider.opened.getFirst().getVersion());

            var recover = JavaLSPClient.class.getDeclaredMethod("recoverFromRequestFailure", Throwable.class);
            recover.setAccessible(true);
            recover.invoke(client, new SocketException("Synthetic connection reset"));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (provider.starts.get() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(2, provider.starts.get());
            client.ensureInit();
            drain(client);

            assertEquals(List.of("open", "open"), provider.events);
            assertEquals(editor.getBuffer().getString(), provider.opened.getLast().getText());
            assertEquals(List.of(), provider.protocolErrors);
        } finally {
            client.shutdown();
        }
    }

    @Test
    void externalReloadKeepsSingleOwnerDocumentOpen() throws Exception {
        var provider = new RecordingProvider();
        var client = client(provider);
        try {
            start(client);
            var editor = open(client);
            drain(client);

            editor.getBuffer().replaceContentsFromExternal("class Example { int updated; }\n");
            client.didSave(editor);
            drain(client);

            assertEquals(List.of("open"), provider.events);
            assertEquals(editor.getBuffer().getString(), provider.text);
            assertEquals(List.of(), provider.protocolErrors);
        } finally {
            client.shutdown();
        }
    }

    @Test
    void externalReloadStaysOrderedWithPendingAndSubsequentEdits() throws Exception {
        var provider = new RecordingProvider();
        var client = client(provider);
        try {
            start(client);
            var editor = open(client);
            drain(client);
            var queue = (AsyncLspRequestQueue) field(JavaLSPClient.class, "_lspRequestQueue").get(client);
            var entered = new CompletableFuture<Void>();
            var release = new CompletableFuture<Void>();
            queue.execute("hold changes for reload", () -> {
                entered.complete(null);
                release.join();
            });
            entered.get(5, TimeUnit.SECONDS);
            try {
                editor.getBuffer().insert("// pending \uD83D\uDE00\n\n");
                editor.getBuffer().replaceContentsFromExternal("class Example {\n  int updated;\n}\n");
                editor.getBuffer().insert("// after reload\n");
                editor.getBuffer().replaceContentsFromExternal("");
                editor.getBuffer().insert("class Example { int finalVersion; }");
                client.didSave(editor);
            } finally {
                release.complete(null);
            }
            drain(client);

            assertEquals(List.of("open"), provider.events);
            assertEquals(editor.getBuffer().getString(), provider.text);
            assertEquals(List.of(), provider.protocolErrors);
        } finally {
            client.shutdown();
        }
    }

    @Test
    void externalReloadUpdatesSharedDocumentWithoutClosingIt() throws Exception {
        var provider = new RecordingProvider();
        var client = client(provider);
        try {
            start(client);
            var editor = open(client);
            open(client);
            drain(client);

            editor.getBuffer().replaceContentsFromExternal("class Example { int updated; }\n");
            editor.getBuffer().insert("// after reload\n");
            client.didSave(editor);
            drain(client);

            assertEquals(List.of("open"), provider.events);
            assertEquals(editor.getBuffer().getString(), provider.text);
            assertEquals(List.of(), provider.protocolErrors);
        } finally {
            client.shutdown();
        }
    }

    private JavaLSPClient client(RecordingProvider provider) throws Exception {
        var client = new JavaLSPClient(provider);
        field(JavaLSPClient.class, "_swimHomePath").set(client, tempDir.resolve("swim-home"));
        return client;
    }

    private void start(JavaLSPClient client) {
        client.startServer(tempDir);
        client.ensureInit();
    }

    private BufferContext open(JavaLSPClient client) throws Exception {
        // A plain extension avoids loading the real plugin; all content is synthetic.
        Path file = tempDir.resolve("Example.txt");
        if (!Files.exists(file)) {
            Files.writeString(file, "class Example {}\n");
        }
        var context = new BufferContext(Rect.create(0, 0, 80, 20), file);
        field(Buffer.class, "_languageMode").set(context.getBuffer(), client);
        client.didOpen(context);
        return context;
    }

    private static Field field(Class<?> type, String name) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void drain(JavaLSPClient client) throws Exception {
        var barrier = new CompletableFuture<Void>();
        var queue = (AsyncLspRequestQueue) field(JavaLSPClient.class, "_lspRequestQueue").get(client);
        queue.execute("test barrier", () -> barrier.complete(null));
        barrier.get(5, TimeUnit.SECONDS);
    }

    private static final class RecordingProvider implements JavaLspProvider, LanguageServer, TextDocumentService {
        final AtomicInteger starts = new AtomicInteger();
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> protocolErrors = new CopyOnWriteArrayList<>();
        final List<TextDocumentItem> opened = new CopyOnWriteArrayList<>();
        volatile String text;

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public Session start(Path project, Path workspace, LanguageClient client, ClientCapabilities capabilities,
                Object options, long timeoutSeconds) {
            text = null;
            starts.incrementAndGet();
            return new Session(this, new ServerCapabilities(), () -> {}, "test");
        }

        @Override
        public void didOpen(DidOpenTextDocumentParams params) {
            if (text != null) {
                protocolErrors.add("Duplicate didOpen");
            }
            text = params.getTextDocument().getText();
            opened.add(params.getTextDocument());
            events.add("open");
        }

        @Override
        public void didChange(DidChangeTextDocumentParams params) {
            if (text == null) {
                protocolErrors.add("didChange on closed document");
                return;
            }
            for (var change : params.getContentChanges()) {
                if (change.getRange() == null) {
                    protocolErrors.add("NetBeans requires an explicit edit range");
                } else {
                    int start = offset(text, change.getRange().getStart());
                    int end = offset(text, change.getRange().getEnd());
                    text = text.substring(0, start) + change.getText() + text.substring(end);
                }
            }
        }

        private static int offset(String text, Position position) {
            int offset = 0;
            for (int line = 0; line < position.getLine(); line++) {
                offset = text.indexOf('\n', offset) + 1;
            }
            return offset + position.getCharacter();
        }

        @Override
        public void didClose(DidCloseTextDocumentParams params) {
            if (text == null) {
                protocolErrors.add("Duplicate didClose");
            }
            text = null;
            events.add("close");
        }

        @Override
        public void didSave(DidSaveTextDocumentParams params) {
        }

        @Override
        public CompletableFuture<InitializeResult> initialize(InitializeParams params) {
            return CompletableFuture.completedFuture(new InitializeResult());
        }

        @Override
        public CompletableFuture<Object> shutdown() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void exit() {
        }

        @Override
        public TextDocumentService getTextDocumentService() {
            return this;
        }

        @Override
        public WorkspaceService getWorkspaceService() {
            throw new UnsupportedOperationException();
        }
    }
}
