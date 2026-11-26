package org.fisk.swim.lsp.java;

import java.nio.file.Path;

import org.eclipse.lsp4j.ClientCapabilities;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;

interface JavaLspProvider extends AutoCloseable {
    record Session(LanguageServer server, ServerCapabilities capabilities, AutoCloseable closeable, String description) {
    }

    boolean isAvailable();

    @Override
    default void close() {
    }

    Session start(
            Path projectPath,
            Path workspacePath,
            LanguageClient client,
            ClientCapabilities clientCapabilities,
            Object initializationOptions,
            long timeoutSeconds) throws Exception;
}
