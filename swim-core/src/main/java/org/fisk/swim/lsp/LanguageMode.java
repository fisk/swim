package org.fisk.swim.lsp;

import org.eclipse.lsp4j.TextDocumentItem;
import org.fisk.swim.text.AttributedString;
import org.fisk.swim.text.BufferContext;
import org.fisk.swim.text.Settings;

public interface LanguageMode {
    void didInsert(BufferContext bufferContext, int position, String str);
    void didRemove(BufferContext bufferContext, int startPosition, int endPosition);
    void willSave(BufferContext bufferContext);
    void didSave(BufferContext bufferContext);
    void didClose(BufferContext bufferContext);
    void didOpen(BufferContext bufferContext);

    /** Synchronizes a complete buffer replacement after its text and layout have changed. */
    default void didReplace(BufferContext bufferContext, String previousText) {
        didClose(bufferContext);
        didOpen(bufferContext);
    }

    int getIndentationLevel(BufferContext bufferContext);
    boolean isIndentationEnd(BufferContext bufferContext, String chracter);
    TextDocumentItem getTextDocument(BufferContext bufferContext);
    void applyColouring(BufferContext bufferContext, AttributedString str);

    default boolean canReuseAttributedStringCacheAfterEdit(BufferContext bufferContext) {
        return false;
    }

    /**
     * Restart the language server backing this buffer, if it has one.
     *
     * @return whether a restart was started
     */
    default boolean restartServer(BufferContext bufferContext) {
        return false;
    }

    /**
     * Whether saving this language should remove spaces and tabs at the end of
     * each line. Plain text deliberately keeps its whitespace unchanged.
     */
    default boolean trimTrailingWhitespaceOnSave(BufferContext bufferContext) {
        return false;
    }

    /**
     * Gives a language mode one opportunity to normalize buffer contents before
     * a save is announced to tools or written to disk.
     */
    default String transformOnSave(BufferContext bufferContext, String contents) {
        return contents;
    }

    default String getIndentationString(BufferContext bufferContext) {
        return Settings.getIndentationString();
    }

    default void handleInsertedCharacter(BufferContext bufferContext, char insertedCharacter) {
    }

    default void handleBackspace(BufferContext bufferContext) {
    }

    default boolean hasCompletionSession() {
        return false;
    }

    default boolean selectNextCompletion() {
        return false;
    }

    default boolean selectPreviousCompletion() {
        return false;
    }

    default boolean pageNextCompletion() {
        return false;
    }

    default boolean pagePreviousCompletion() {
        return false;
    }

    default boolean acceptCompletion(BufferContext bufferContext) {
        return false;
    }

    default boolean acceptCompletionWithCharacter(BufferContext bufferContext, char character) {
        return false;
    }

    default boolean cancelCompletion() {
        return false;
    }

    default boolean triggerCompletion(BufferContext bufferContext) {
        return false;
    }

    default boolean isCommitCharacter(char character) {
        return false;
    }

    default boolean hasActiveSnippet() {
        return false;
    }

    default void cancelSnippet() {
    }

    default boolean jumpToNextSnippetStop(BufferContext bufferContext) {
        return false;
    }

    default boolean jumpToPreviousSnippetStop(BufferContext bufferContext) {
        return false;
    }

    default boolean handleSnippetCharacter(BufferContext bufferContext, char character) {
        return false;
    }

    default void handleSnippetBackspace(int startPosition, int endPosition) {
    }
}
