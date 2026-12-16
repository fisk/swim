package org.fisk.swim.nemo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.fisk.swim.EventThread;
import org.fisk.swim.text.BufferContext;
import org.fisk.swim.ui.ChatPanelView;
import org.fisk.swim.ui.HeadlessWindowHarness;
import org.fisk.swim.ui.Rect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.fisk.swim.event.KeyStroke;
import org.fisk.swim.event.KeyType;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

class NemoChatIT {
    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        NemoClient.getInstance().resetForTests();
        EventThread.shutdownInstance();
    }

    @Test
    void detachedWorkspaceClearsThinkingWhenRequestCompletes() throws Exception {
        checkDetachedWorkspaceTerminalState("handleResponse");
    }

    @Test
    void detachedWorkspaceClearsThinkingWhenRequestFails() throws Exception {
        checkDetachedWorkspaceTerminalState("handleFailure");
    }

    @Test
    void detachedWorkspaceClearsThinkingWhenRequestIsAborted() throws Exception {
        checkDetachedWorkspaceTerminalState("abortConversation");
    }

    private void checkDetachedWorkspaceTerminalState(String transition) throws Exception {
        String originalUserHome = switchToTempUserHome();
        Files.createDirectories(tempDir.resolve(".git"));
        try (var harness = HeadlessWindowHarness.create(writeFile("background.txt", "text"), 80, 16)) {
            var window = harness.getWindow();
            var client = NemoClient.getInstance();
            client.runWorkspace(window.getBufferContext(), "");
            var panel = assertInstanceOf(ChatPanelView.class, window.getActiveView());
            var conversations = (Map<?, ?>) HeadlessWindowHarness.getField(client, "_conversations");
            Object conversation = conversations.get(client.conversationIdForPanel(panel));
            for (var entry : Map.<String, Object>of("_pending", true, "_activeRequestId", 1L,
                    "_pendingStartedAtMillis", System.currentTimeMillis(), "_worker", new Thread()).entrySet()) {
                Field field = conversation.getClass().getDeclaredField(entry.getKey());
                field.setAccessible(true);
                field.set(conversation, entry.getValue());
            }
            panel.setPending(true);
            assertTrue(window.switchToWorkspaceIndex(0));
            assertEquals(null, panel.getParent());

            Method method;
            if (transition.equals("handleResponse")) {
                method = NemoClient.class.getDeclaredMethod(transition, conversation.getClass(),
                        long.class, NemoClient.ResponseResult.class);
                method.setAccessible(true);
                method.invoke(client, conversation, 1L, new NemoClient.ResponseResult("Background answer", 12));
            } else if (transition.equals("handleFailure")) {
                method = NemoClient.class.getDeclaredMethod(transition, conversation.getClass(), long.class, String.class);
                method.setAccessible(true);
                method.invoke(client, conversation, 1L, "Nemo failed: test failure");
            } else {
                method = NemoClient.class.getDeclaredMethod(transition, conversation.getClass());
                method.setAccessible(true);
                assertEquals(true, method.invoke(client, conversation));
            }

            assertEquals(false, HeadlessWindowHarness.getField(panel, "_pending"));
            assertTrue(window.switchToWorkspaceIndex(1));
            assertSame(panel, window.getActiveView());
            assertFalse(displayLines(panel).stream().anyMatch(line -> line.contains("*thinking*")));
            if (transition.equals("handleResponse")) {
                assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("Background answer")));
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(15)
    void chatsAcrossMultipleTurnsAndCompletesToolRoundWithoutErrors() throws Exception {
        var requestCount = new AtomicInteger();
        var server = startServer(requestCount, List.of(
                toolCallResponse("call_1", "list_files", "{\"path\":\".\",\"max_results\":5}"),
                textResponse("Tool-assisted answer"),
                textResponse("Follow-up answer")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Which files are not committed?");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Tool-assisted answer");

                submit(panel, "And what file am I in?");
                waitForLine(panel, "nemo> Follow-up answer");

                var transcript = displayLines(panel);
                assertTrue(transcript.stream().anyMatch(line -> line.contains("me> Which files are not committed?")));
                assertTrue(transcript.stream().anyMatch(line -> line.contains("tool> list_files: path=.")));
                assertTrue(transcript.stream().anyMatch(line -> line.contains("nemo> Tool-assisted answer")));
                assertTrue(transcript.stream().anyMatch(line -> line.contains("me> And what file am I in?")));
                assertTrue(transcript.stream().anyMatch(line -> line.contains("nemo> Follow-up answer")));
                assertFalse(transcript.stream().anyMatch(line -> line.contains("Nemo failed")));
                assertTrue(requestCount.get() >= 3);
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void nemoWorkspaceStartsFreshConversationInsteadOfReusingOverlayConversation() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Files.createDirectories(tempDir.resolve(".git"));
        try (var harness = HeadlessWindowHarness.create(writeFile("workspace-session.txt", "class Demo {}\n"), 80, 16)) {
            var window = harness.getWindow();
            var context = window.getBufferContext();

            NemoClient.getInstance().run(window.getBufferContext(), "");
            var overlay = assertInstanceOf(ChatPanelView.class, window.getPanelView());

            NemoClient.getInstance().runWorkspace(window.getBufferContext(), "");
            var workspace = assertInstanceOf(ChatPanelView.class, window.getActiveView());

            assertNotSame(overlay, workspace);
            assertFalse(window.isShowingPanel());

            NemoClient.getInstance().run(context, "");
            assertSame(overlay, window.getPanelView());
            window.hidePanel();
            window.switchToWorkspaceIndex(0);
            NemoClient.getInstance().run(window.getBufferContext(), "");
            assertSame(overlay, window.getPanelView());

            String overlayId = NemoClient.getInstance().conversationIdForPanel(overlay);
            window.hidePanel();
            NemoClient.getInstance().runWorkspace(window.getBufferContext(), "");
            NemoClient.getInstance().checkpointForReload();
            NemoClient.getInstance().resetForTests();
            window.switchToWorkspaceIndex(0);
            NemoClient.getInstance().run(window.getBufferContext(), "");
            assertEquals(overlayId, NemoClient.getInstance().conversationIdForPanel(
                    assertInstanceOf(ChatPanelView.class, window.getPanelView())));
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void nemoChatCommandStartsFreshConversationInWorkspaceTab() throws Exception {
        String originalUserHome = switchToTempUserHome();
        try (var harness = HeadlessWindowHarness.create(writeFile("chat-command-session.txt", "class Demo {}\n"), 80, 16)) {
            var window = harness.getWindow();
            NemoClient.getInstance().run(window.getBufferContext(), "");
            var overlay = assertInstanceOf(ChatPanelView.class, window.getPanelView());

            for (char character : ":nemo First line".toCharArray()) {
                dispatch(overlay, new KeyStroke(character, false, false));
            }
            dispatch(overlay, new KeyStroke(KeyType.Enter, false, false, true));
            for (char character : "Second line".toCharArray()) {
                dispatch(overlay, new KeyStroke(character, false, false));
            }
            dispatch(overlay, new KeyStroke(KeyType.Enter));

            var workspace = assertInstanceOf(ChatPanelView.class, window.getActiveView());
            assertNotSame(overlay, workspace);
            assertFalse(window.isShowingPanel());
            assertTrue(Files.readString(tempDir.resolve(".swim/nemo/sessions.json"))
                    .contains("First line\\nSecond line"));
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void reloadRestoresTheExactOverlayAndNemoWorkspaceConversations() throws Exception {
        String originalUserHome = switchToTempUserHome();
        try (var harness = HeadlessWindowHarness.create(writeFile("reload-nemo.txt", "class Demo {}\n"), 80, 16)) {
            var window = harness.getWindow();
            NemoClient nemo = NemoClient.getInstance();
            nemo.run(window.getBufferContext(), "");
            String overlayId = nemo.conversationIdForPanel(assertInstanceOf(ChatPanelView.class, window.getPanelView()));

            nemo.runWorkspace(window.getBufferContext(), "");
            String workspaceId = nemo.conversationIdForPanel(assertInstanceOf(ChatPanelView.class, window.getActiveView()));
            assertNotSame(overlayId, workspaceId);
            nemo.restoreOverlayConversation(overlayId, window.getBufferContext());

            Method createSession = window.getClass().getDeclaredMethod("createSession");
            createSession.setAccessible(true);
            var session = (org.fisk.swim.config.EditorSession) createSession.invoke(window);
            assertTrue(session.workspaces().stream().anyMatch(workspace -> "NEMO".equals(workspace.kind())
                    && workspaceId.equals(workspace.conversationId())));
            nemo.checkpointForReload();
            nemo.resetForTests();

            Method restoreSessionWorkspaces = window.getClass().getDeclaredMethod("restoreSessionWorkspaces",
                    org.fisk.swim.config.EditorSession.class);
            restoreSessionWorkspaces.setAccessible(true);
            restoreSessionWorkspaces.invoke(window, session);

            assertEquals(overlayId, nemo.conversationIdForPanel(assertInstanceOf(ChatPanelView.class, window.getPanelView())));
            Field workspaceOrder = window.getClass().getDeclaredField("_workspaceOrder");
            workspaceOrder.setAccessible(true);
            boolean restoredWorkspace = false;
            for (Object workspace : (List<?>) workspaceOrder.get(window)) {
                Field kind = workspace.getClass().getDeclaredField("_kind");
                Field nemoView = workspace.getClass().getDeclaredField("_nemoView");
                kind.setAccessible(true);
                nemoView.setAccessible(true);
                if ("NEMO".equals(String.valueOf(kind.get(workspace)))) {
                    restoredWorkspace |= workspaceId.equals(nemo.conversationIdForPanel((ChatPanelView) nemoView.get(workspace)));
                }
            }
            assertTrue(restoredWorkspace);
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void renamingNemoWorkspaceKeepsItsPanelAndPersistedConversationId() throws Exception {
        String originalUserHome = switchToTempUserHome();
        try (var harness = HeadlessWindowHarness.create(writeFile("rename-nemo.txt", "text\n"), 80, 16)) {
            var window = harness.getWindow();
            NemoClient nemo = NemoClient.getInstance();
            nemo.runWorkspace(window.getBufferContext(), "");
            var panel = assertInstanceOf(ChatPanelView.class, window.getActiveView());
            String id = nemo.conversationIdForPanel(panel);

            submit(panel, ":rename Renamed workspace");

            assertSame(panel, window.getActiveView());
            assertFalse(window.isShowingPanel());
            assertEquals(id, nemo.conversationIdForPanel(panel));
            Method createSession = window.getClass().getDeclaredMethod("createSession");
            createSession.setAccessible(true);
            var session = (org.fisk.swim.config.EditorSession) createSession.invoke(window);
            assertTrue(session.workspaces().stream().anyMatch(workspace -> "NEMO".equals(workspace.kind())
                    && id.equals(workspace.conversationId())));
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void reloadConstructsWindowBeforeRestoringNemoOverlay() throws Exception {
        String originalUserHome = switchToTempUserHome();
        String restoreProperty = "swim.session.restore_on_reload";
        String previousRestore = System.getProperty(restoreProperty);
        org.fisk.swim.terminal.TerminalContextTestSupport.install(80, 20);
        try {
            System.clearProperty(restoreProperty);
            Path file = writeFile("reload-startup.txt", "startup sentinel\n");
            org.fisk.swim.ui.Window.createInstance(file);
            var window = org.fisk.swim.ui.Window.getInstance();
            NemoClient nemo = NemoClient.getInstance();
            nemo.run(window.getBufferContext(), "");
            String overlayId = nemo.conversationIdForPanel((ChatPanelView) window.getPanelView());
            nemo.runWorkspace(window.getBufferContext(), "");
            String workspaceId = nemo.conversationIdForPanel((ChatPanelView) window.getActiveView());
            window.switchToWorkspaceIndex(0);
            nemo.restoreOverlayConversation(overlayId, window.getBufferContext());
            window.saveSessionForReload();
            nemo.checkpointForReload();
            window.dispose();
            nemo.resetForTests();

            System.setProperty(restoreProperty, "true");
            org.fisk.swim.ui.Window.createInstance(file);
            window = org.fisk.swim.ui.Window.getInstance();
            assertEquals(overlayId, nemo.conversationIdForPanel(
                    assertInstanceOf(ChatPanelView.class, window.getPanelView())));
            window.hidePanel();
            assertEquals(file.toAbsolutePath(), window.getBufferContext().getBuffer().getPath());
            window.switchToWorkspaceIndex(1);
            assertEquals(workspaceId, nemo.conversationIdForPanel(
                    assertInstanceOf(ChatPanelView.class, window.getActiveView())));
        } finally {
            System.clearProperty(restoreProperty);
            if (org.fisk.swim.ui.Window.getInstance() != null) {
                org.fisk.swim.ui.Window.getInstance().dispose();
            }
            org.fisk.swim.terminal.TerminalContext.shutdownInstance();
            if (previousRestore != null) System.setProperty(restoreProperty, previousRestore);
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void reloadRestoresTheExactOverlayWhenNoWorkspaceWasSerializable() throws Exception {
        String originalUserHome = switchToTempUserHome();
        String restoreProperty = "swim.session.restore_on_reload";
        String previousRestore = System.getProperty(restoreProperty);
        org.fisk.swim.terminal.TerminalContextTestSupport.install(80, 20);
        try {
            System.clearProperty(restoreProperty);
            Path file = writeFile("overlay-only-reload.txt", "overlay sentinel\n");
            org.fisk.swim.ui.Window.createInstance(file);
            var window = org.fisk.swim.ui.Window.getInstance();
            NemoClient nemo = NemoClient.getInstance();
            nemo.run(window.getBufferContext(), "");
            String overlayId = nemo.conversationIdForPanel(
                    assertInstanceOf(ChatPanelView.class, window.getPanelView()));
            nemo.checkpointForReload();
            org.fisk.swim.config.EditorConfigStore.saveSession(org.fisk.swim.config.EditorPaths.fromUserHome(),
                    new org.fisk.swim.config.EditorSession(List.of(), null, List.of(), 0, overlayId));
            window.dispose();
            nemo.resetForTests();

            System.setProperty(restoreProperty, "true");
            org.fisk.swim.ui.Window.createInstance(file);
            window = org.fisk.swim.ui.Window.getInstance();

            assertEquals(overlayId, nemo.conversationIdForPanel(
                    assertInstanceOf(ChatPanelView.class, window.getPanelView())));
        } finally {
            System.clearProperty(restoreProperty);
            if (org.fisk.swim.ui.Window.getInstance() != null) {
                org.fisk.swim.ui.Window.getInstance().dispose();
            }
            org.fisk.swim.terminal.TerminalContext.shutdownInstance();
            if (previousRestore != null) System.setProperty(restoreProperty, previousRestore);
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(15)
    void goalCommandPersistsAndAddsTheObjectiveToEveryRequest() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<>("");
        var server = startServer(requestCount, requestBody, List.of(textResponse("Goal-aware answer")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            Path file = writeFile("goal.txt", "class Goal {}\n");
            try (var harness = HeadlessWindowHarness.create(file, 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();
                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);

                submit(panel, ":goal Fix the parser regression");
                waitForLine(panel, "Active goal set: Fix the parser regression");
                submit(panel, "Please start.");
                waitForLine(panel, "Goal-aware answer");
                assertTrue(requestBody.get().contains("goal> Active goal: Fix the parser regression"));
                assertTrue(Files.readString(tempDir.resolve(".swim/nemo/sessions.json"))
                        .contains("Fix the parser regression"));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void showsToolProgressBeforeFinalAnswerArrives() throws Exception {
        var requestCount = new AtomicInteger();
        var server = startServer(requestCount, List.of(0L, 1500L), List.of(
                toolCallResponse("call_1", "list_files", "{\"path\":\".\",\"max_results\":5}"),
                textResponse("Delayed answer")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Which files are here?");
                var panel = waitForPanel(window);
                waitForLine(panel, "tool> list_files: path=., max_results=5 ...");
                assertFalse(displayLines(panel).stream().anyMatch(line -> line.contains("nemo> Delayed answer")));
                waitForLine(panel, "nemo> Delayed answer");
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void delegateTaskRunsSubAgentAndReturnsResultToParent() throws Exception {
        var requestCount = new AtomicInteger();
        var server = startDelegationServer(requestCount);
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Delegate this inspection");
                var panel = waitForPanel(window);
                waitForLine(panel, "tool> delegate_task: title=Docs");
                waitForLine(panel, "nemo> Parent saw delegated start.");

                var workerToolConfiguration = NemoClient.Configuration.builder()
                        .workspaceRoot(tempDir)
                        .build();
                String status = NemoClient.executeTool(workerToolConfiguration, window.getBufferContext(),
                        new NemoClient.ToolCall("status", "worker_status", json(Map.of())));
                assertTrue(status.contains("session-2 | Docs | running"));

                submit(panel, ":workers");
                waitForLine(panel, "session-2 | Docs");

                String joined = NemoClient.executeTool(workerToolConfiguration, window.getBufferContext(),
                        new NemoClient.ToolCall("join", "join_worker", json(Map.of(
                                "session_id", "session-2",
                                "timeout_seconds", 5))));
                assertTrue(joined.contains("Sub-agent completed."));

                submit(panel, ":switch session-2");
                panel = waitForPanel(window);
                waitForLine(panel, "nemo> Sub-agent completed.");

                assertTrue(requestCount.get() >= 3);
                assertFalse(displayLines(panel).stream().anyMatch(line -> line.contains("Nemo failed")));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void parentModelTimeoutDoesNotCancelDelegatedWorker() throws Exception {
        var releaseParent = new java.util.concurrent.CountDownLatch(1);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(executor);
        server.createContext("/responses", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonObject response;
            if (body.contains("You are a Nemo sub-agent delegated")) {
                response = responsesTextResponse("Delegated fixture completed.");
            } else if (body.contains("Started sub-agent worker")) {
                try {
                    releaseParent.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
                return;
            } else {
                response = responsesTextResponse("");
                var call = new JsonObject();
                call.addProperty("type", "function_call");
                call.addProperty("call_id", "delegate-fixture");
                call.addProperty("name", "delegate_task");
                call.addProperty("arguments", "{\"title\":\"Fixture\",\"task\":\"Return fixture completion.\"}");
                response.getAsJsonArray("output").set(0, call);
            }
            byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        String originalUserHome = System.getProperty("user.home");
        try {
            writeResponsesConfig(server);
            Files.writeString(tempDir.resolve(".swim/nemo/nemo.conf"),
                    "\ntimeout_seconds=1\nmax_retries=0\n", java.nio.file.StandardOpenOption.APPEND);
            switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "Fixture source\n"), 100, 24)) {
                EventThread.getInstance().start();
                var context = harness.getWindow().getBufferContext();
                NemoClient.getInstance().run(context, "Delegate this fixture");
                var panel = waitForPanel(harness.getWindow());
                waitForLine(panel, "model request timed out (timeout_seconds=1)");
                assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains(":workers")));
                var configuration = NemoClient.Configuration.builder().workspaceRoot(tempDir).build();
                String worker = NemoClient.executeTool(configuration, context,
                        new NemoClient.ToolCall("join-fixture", "join_worker", json(Map.of(
                                "session_id", "session-2", "timeout_seconds", 3))));
                assertTrue(worker.contains("Delegated fixture completed."));
                assertFalse(worker.contains("Nemo failed:"));
            }
        } finally {
            releaseParent.countDown();
            server.stop(0);
            executor.shutdownNow();
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(20)
    void parentPaneApprovesSubAgentCommandWithoutSwitchingSessions() throws Exception {
        var requestCount = new AtomicInteger();
        String commandArguments = "{\"command\":\"printf ok; touch subagent-approved.txt\"}";
        var server = startSubAgentApprovalServer(requestCount, commandArguments);
        try {
            writeApprovalConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 20)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Delegate a command");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Parent saw delegated start.");
                waitForLine(panel, "Approval required: command policy escalation");
                waitForLine(panel, "session: session-2 | Build");
                assertTrue(panel.getCommandMenuState().title().startsWith("approval options\n"));
                assertEquals("Approve once", panel.getCommandMenuState().selectedMatch().displayLabel());

                dispatch(panel, new KeyStroke(KeyType.Enter));
                waitForLine(panel, "Approved approval-1 for session-2 (Build).");

                var workerToolConfiguration = NemoClient.Configuration.builder()
                        .workspaceRoot(tempDir)
                        .build();
                String joined = NemoClient.executeTool(workerToolConfiguration, window.getBufferContext(),
                        new NemoClient.ToolCall("join", "join_worker", json(Map.of(
                                "session_id", "session-2",
                                "timeout_seconds", 5))));
                assertTrue(joined.contains("Sub-agent command approved."));
                assertTrue(Files.exists(tempDir.resolve("subagent-approved.txt")));
                assertTrue(requestCount.get() >= 4);
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(20)
    void tellQueuesMessageForRunningWorkerAndWorkerReceivesFollowUp() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<>("");
        var server = startServer(requestCount, requestBody, 600, List.of(
                textResponse("First answer"),
                textResponse("Queued answer")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 20)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "First question");
                var panel = waitForPanel(window);
                waitForThinking(panel);

                submit(panel, ":new Coordinator");
                panel = waitForPanel(window);
                waitForLine(panel, "Created session-2 (Coordinator).");

                submit(panel, ":tell session-1 Please include the queued correction.");
                waitForLine(panel, "Queued message for session-1 (Session 1).");

                submit(panel, ":switch session-1");
                panel = waitForPanel(window);
                waitForLine(panel, "nemo> Queued answer");

                assertTrue(requestBody.get().contains("Additional user message(s) arrived while this worker was already running."));
                assertTrue(requestBody.get().contains("Please include the queued correction."));
                assertTrue(requestCount.get() >= 2);
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(20)
    void chatCallsApprovedMcpToolAndReturnsResultToModel() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<>("");
        var server = startServer(requestCount, requestBody, 0, List.of(
                toolCallResponse("call_mcp", "mcp__mock__echo", "{\"message\":\"hello from mcp\"}"),
                textResponse("MCP answer")));
        try {
            writeMcpConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 20)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Use the MCP echo tool");
                var panel = waitForPanel(window);
                waitForLine(panel, "Approval required: MCP tool call");
                assertTrue(panel.getCommandMenuState().title().startsWith("approval options\n"));
                assertEquals("Approve once", panel.getCommandMenuState().selectedMatch().displayLabel());

                dispatch(panel, new KeyStroke(KeyType.Enter));
                waitForLine(panel, "tool> mcp__mock__echo: message=hello from mcp -> echo: hello from mcp");
                waitForLine(panel, "nemo> MCP answer");

                assertTrue(requestBody.get().contains("mcp__mock__echo"));
                assertTrue(requestBody.get().contains("echo: hello from mcp"));
                assertTrue(requestCount.get() >= 2);
                assertFalse(displayLines(panel).stream().anyMatch(line -> line.contains("Nemo failed")));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void openAiCompatibleUsesLangChainChatResponses() throws Exception {
        var requestCount = new AtomicInteger();
        var server = startServer(requestCount, List.of(textResponse("Hello from langchain4j")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Hi");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Hello from langchain4j");

                assertEquals(1, requestCount.get());
                assertFalse(displayLines(panel).stream().anyMatch(line -> line.contains("Nemo failed")));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void appliesWriteFileToolToCurrentBufferAndDisk() throws Exception {
        var requestCount = new AtomicInteger();
        var server = startServer(requestCount, List.of(
                writeFileResponse("chat.txt", "class Updated {}\n"),
                textResponse("Updated file")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Update this file");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Updated file");

                assertTrue(requestCount.get() >= 2);
                assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("me> Update this file")));
                assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("-class Demo {}")));
                assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("+class Updated {}")));
                assertEquals("class Updated {}\n", Files.readString(tempDir.resolve("chat.txt")));
                assertEquals("class Updated {}\n", window.getBufferContext().getBuffer().getString());
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(20)
    void approvesRestrictedCommandAndPersistsExactRule() throws Exception {
        var requestCount = new AtomicInteger();
        String arguments = "{\"command\":\"printf ok; touch approved.txt\"}";
        var server = startServer(requestCount, List.of(
                toolCallResponse("call_1", "run_command", arguments),
                textResponse("First approved"),
                toolCallResponse("call_2", "run_command", arguments),
                textResponse("Second approved")));
        try {
            writeApprovalConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Run the restricted command");
                var panel = waitForPanel(window);
                waitForLine(panel, "Approval required:");
                waitForLine(panel, "Approval options open in the menu.");
                assertTrue(panel.getCommandMenuState().title().startsWith("approval options\n"));
                assertTrue(panel.getCommandMenuState().title().contains("run blocked command: printf ok; touch approved.txt"));
                assertTrue(panel.getCommandMenuState().matches().stream()
                        .noneMatch(spec -> spec.description().contains("printf ok; touch approved.txt")));
                assertEquals(List.of("Approve once", "Approve shell 10m", "Approve always", "Deny"),
                        panel.getCommandMenuState().matches().stream()
                                .map(org.fisk.swim.ui.CommandView.CommandSpec::displayLabel)
                                .toList());
                assertTrue(panel.getCommandMenuState().matches().stream()
                        .anyMatch(spec -> spec.primaryName().equals("approve")
                                && spec.arguments().equals("approval-1")
                                && spec.replacementText().equals("approve approval-1")));
                assertTrue(panel.getCommandMenuState().matches().stream()
                        .anyMatch(spec -> spec.primaryName().equals("approve")
                                && spec.arguments().equals("approval-1 always")
                                && spec.replacementText().equals("approve approval-1 always")));
                dispatch(panel, new KeyStroke(KeyType.ArrowDown));
                dispatch(panel, new KeyStroke(KeyType.ArrowDown));
                assertEquals("approval-1 always", panel.getCommandMenuState().selectedMatch().arguments());
                dispatch(panel, new KeyStroke(KeyType.Enter));
                waitForLine(panel, "nemo> First approved");
                assertTrue(Files.exists(tempDir.resolve("approved.txt")));

                submit(panel, "Run it again");
                waitForLine(panel, "nemo> Second approved");

                long approvalPrompts = displayLines(panel).stream()
                        .filter(line -> line.contains("Approval required:"))
                        .count();
                assertEquals(1, approvalPrompts);
                assertTrue(Files.readString(tempDir.resolve(".swim/nemo/approvals.json")).contains("run_command"));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(20)
    void shellCommandApprovalForTenMinutesAppliesAcrossNemoSessions() throws Exception {
        var requestCount = new AtomicInteger();
        String firstArguments = "{\"command\":\"printf first; touch first-approved.txt\"}";
        String secondArguments = "{\"command\":\"printf second; touch second-approved.txt\"}";
        var server = startServer(requestCount, List.of(
                toolCallResponse("call_1", "run_command", firstArguments),
                textResponse("First approved"),
                toolCallResponse("call_2", "run_command", secondArguments),
                textResponse("Second approved")));
        try {
            writeApprovalConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Run a restricted command");
                var panel = waitForPanel(window);
                waitForLine(panel, "Approval required:");
                assertTrue(panel.getCommandMenuState().title().startsWith("approval options\n"));
                assertEquals(List.of("Approve once", "Approve shell 10m", "Approve always", "Deny"),
                        panel.getCommandMenuState().matches().stream()
                                .map(org.fisk.swim.ui.CommandView.CommandSpec::displayLabel)
                                .toList());
                dispatch(panel, new KeyStroke(KeyType.ArrowDown));
                assertEquals("approval-1 shell-10m", panel.getCommandMenuState().selectedMatch().arguments());
                dispatch(panel, new KeyStroke(KeyType.Enter));
                waitForLine(panel, "Approved approval-1 and shell commands for 10 minutes.");
                waitForLine(panel, "nemo> First approved");
                assertTrue(Files.exists(tempDir.resolve("first-approved.txt")));

                submit(panel, ":new Other");
                panel = waitForPanel(window);
                waitForLine(panel, "Created session-2 (Other).");
                submit(panel, "Run another restricted command");
                waitForLine(panel, "nemo> Second approved");
                assertTrue(Files.exists(tempDir.resolve("second-approved.txt")));
                assertFalse(displayLines(panel).stream().anyMatch(line -> line.contains("Approval required:")));
                assertFalse(Files.exists(tempDir.resolve(".swim/nemo/approvals.json")));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void defaultOpenAiCompatibleRequestsOmitStrictAndParallelFlags() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<String>("");
        var server = startServer(requestCount, requestBody, List.of(textResponse("Hello")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Hi");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Hello");

                String body = requestBody.get();
                assertFalse(body.contains("strict_tools"));
                assertFalse(body.contains("parallel_tool_calls"));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void readOnlyPermissionOmitsMutatingToolsFromOpenAiCompatibleRequest() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<String>("");
        var server = startServer(requestCount, requestBody, List.of(textResponse("Hello")));
        try {
            writeReadOnlyConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Inspect this workspace");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Hello");

                String toolPayload = JsonParser.parseString(requestBody.get()).getAsJsonObject()
                        .getAsJsonArray("tools")
                        .toString();
                assertTrue(toolPayload.contains("list_files"));
                assertTrue(toolPayload.contains("read_file"));
                assertTrue(toolPayload.contains("\"git\""));
                assertFalse(toolPayload.contains("run_command"));
                assertFalse(toolPayload.contains("write_file"));
                assertFalse(toolPayload.contains("apply_patch"));
                assertFalse(toolPayload.contains("git_status"));
                assertFalse(toolPayload.contains("git_diff"));
                assertFalse(toolPayload.contains("git_add"));
                assertFalse(toolPayload.contains("git_commit"));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void openAiCompatibleFallbackSurvivesStrictRequestValidation() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<String>("");
        var server = startValidatingServer(requestCount, requestBody, List.of(textResponse("Validated")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Hi");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Validated");

                String body = requestBody.get();
                assertFalse(body.contains("parallel_tool_calls"));
                assertFalse(body.contains("strict_tools"));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void zaiProviderUsesDedicatedZhipuLangChainBackend() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<String>("");
        var server = startZaiServer(requestCount, requestBody, List.of(textResponse("Z.ai answer")));
        try {
            writeZaiConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Hi");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Z.ai answer");

                JsonObject requestJson = JsonParser.parseString(requestBody.get()).getAsJsonObject();
                assertEquals("glm-5", requestJson.get("model").getAsString());
                assertTrue(requestJson.has("messages"));
                assertTrue(requestJson.has("tools"));
                assertTrue(requestJson.has("thinking"));
                assertEquals("enabled", requestJson.getAsJsonObject("thinking").get("type").getAsString());
                assertFalse(requestJson.has("instructions"));
                assertFalse(requestJson.has("store"));
                assertFalse(requestJson.get("stream").getAsBoolean());
                assertEquals(1, requestCount.get());
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void geminiProviderUsesGoogleAiStudioLangChainBackendWithThinkingLevel() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<String>("");
        var requestPath = new AtomicReference<String>("");
        var apiKeyHeader = new AtomicReference<String>("");
        var server = startGeminiServer(requestCount, requestBody, requestPath, apiKeyHeader,
                List.of(geminiTextResponse("Gemini answer")));
        try {
            writeGeminiConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Hi");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Gemini answer");

                assertEquals("/models/gemini-2.5-flash:generateContent", requestPath.get());
                assertEquals("gemini-token", apiKeyHeader.get());
                JsonObject requestJson = JsonParser.parseString(requestBody.get()).getAsJsonObject();
                assertTrue(requestJson.has("contents"));
                assertTrue(requestJson.has("tools"));
                JsonObject generationConfig = requestJson.getAsJsonObject("generationConfig");
                assertEquals(1024, generationConfig.get("maxOutputTokens").getAsInt());
                JsonObject thinkingConfig = generationConfig.getAsJsonObject("thinkingConfig");
                assertEquals("high", thinkingConfig.get("thinkingLevel").getAsString());
                assertTrue(thinkingConfig.get("includeThoughts").getAsBoolean());
                assertEquals(1, requestCount.get());
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void geminiToolCallsPreserveThoughtSignaturesAcrossToolRoundTrips() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<String>("");
        var requestPath = new AtomicReference<String>("");
        var apiKeyHeader = new AtomicReference<String>("");
        var requestBodies = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var server = startGeminiServer(requestCount, requestBody, requestPath, apiKeyHeader, requestBodies,
                List.of(
                        geminiToolCallResponse("call_1", "list_files", json(Map.of(
                                "path", ".",
                                "max_results", 5)), "signed-tool-state"),
                        geminiTextResponse("Gemini tool answer")));
        try {
            writeGeminiConfig(server, false);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "List files");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Gemini tool answer");

                assertEquals(2, requestCount.get());
                JsonObject firstRequest = JsonParser.parseString(requestBodies.get(0)).getAsJsonObject();
                JsonObject firstThinkingConfig = firstRequest.getAsJsonObject("generationConfig")
                        .getAsJsonObject("thinkingConfig");
                assertEquals("high", firstThinkingConfig.get("thinkingLevel").getAsString());
                assertFalse(firstThinkingConfig.has("includeThoughts"));

                JsonObject secondRequest = JsonParser.parseString(requestBodies.get(1)).getAsJsonObject();
                JsonObject functionCallPart = findGeminiPart(secondRequest, "functionCall");
                assertEquals("signed-tool-state", functionCallPart.get("thoughtSignature").getAsString());
                assertEquals("list_files",
                        functionCallPart.getAsJsonObject("functionCall").get("name").getAsString());
                assertEquals("/models/gemini-2.5-flash:generateContent", requestPath.get());
                assertEquals("gemini-token", apiKeyHeader.get());
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(10)
    void responsesWaitsAndRetriesAnUpstreamReset() throws Exception {
        var count = new AtomicInteger();
        var firstRequest = new AtomicLong();
        var secondRequest = new AtomicLong();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/responses", exchange -> {
                if (count.incrementAndGet() == 1) {
                    firstRequest.set(System.nanoTime());
                    sendTestResponse(exchange, 503, "upstream connection terminated");
                } else {
                    secondRequest.set(System.nanoTime());
                    sendTestResponse(exchange, 200, responsesTextResponse("Recovered").toString());
                }
            });
            server.start();
            assertEquals("Recovered", requestWithOneRetry(server).text());
            assertEquals(2, count.get());
            assertTrue(secondRequest.get() - firstRequest.get() >= Duration.ofMillis(500).toNanos());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(10)
    void responsesReportsStatusAndStopsAtTheRetryLimit() throws Exception {
        var count = new AtomicInteger();
        var status = new AtomicInteger(503);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/responses", exchange -> {
                count.incrementAndGet();
                sendTestResponse(exchange, status.get(), "gateway error");
            });
            server.start();
            var exhausted = assertThrows(IOException.class, () -> requestWithOneRetry(server));
            assertTrue(exhausted.getMessage().contains("after 2 attempts: HTTP 503"));
            assertEquals(2, count.get());

            status.set(401);
            var unauthorized = assertThrows(IOException.class, () -> requestWithOneRetry(server));
            assertTrue(unauthorized.getMessage().startsWith("HTTP 401"));
            assertEquals(3, count.get());
        } finally {
            server.stop(0);
        }
    }

    private NemoClient.ResponseResult requestWithOneRetry(HttpServer server) throws Exception {
        var config = NemoClient.Configuration.builder().provider("chatgpt")
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .workspaceRoot(tempDir).maxRetries(1).toolWebSearch(false).build();
        var context = new BufferContext(Rect.create(0, 0, 80, 16), writeFile("chat.txt", "hello"));
        return new NemoResponsesClient().request(config, context,
                List.of(new NemoClient.ChatTurn("me", "Hi")), null);
    }

    private static void sendTestResponse(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    @Test
    @Timeout(15)
    void chatGptProviderUsesResponsesBackendFromResponsesUrl() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<String>("");
        var server = startResponsesServer(requestCount, requestBody, List.of(responsesTextResponse("Native SSO answer")));
        try {
            writeResponsesConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Hi");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Native SSO answer");

                String body = requestBody.get();
                assertTrue(body.contains("\"input\""));
                assertTrue(body.contains("\"instructions\""));
                assertFalse(body.contains("\"messages\""));
                JsonObject requestJson = JsonParser.parseString(body).getAsJsonObject();
                assertFalse(requestJson.get("instructions").getAsString().isBlank());
                assertTrue(requestJson.get("stream").getAsBoolean());
                assertFalse(requestJson.get("store").getAsBoolean());
                assertFalse(requestJson.has("model_reasoning_effort"));
                assertEquals("xhigh", requestJson.getAsJsonObject("reasoning").get("effort").getAsString());
                assertFalse(body.contains("max_output_tokens"));
                assertEquals(1, requestCount.get());
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void chatGptProviderAppendsResponsesPathToBaseUrl() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<String>("");
        var authorizationHeader = new AtomicReference<String>("");
        var server = startResponsesServer("/backend-api/codex/responses", requestCount, requestBody, authorizationHeader,
                List.of(responsesTextResponse("Codex backend answer")));
        try {
            writeChatGptBaseConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 16)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Hi");
                var panel = waitForPanel(window);
                waitForLine(panel, "nemo> Codex backend answer");

                JsonObject requestJson = JsonParser.parseString(requestBody.get()).getAsJsonObject();
                assertTrue(requestJson.has("input"));
                assertTrue(requestJson.has("instructions"));
                assertTrue(requestJson.get("stream").getAsBoolean());
                assertFalse(requestJson.get("store").getAsBoolean());
                assertFalse(requestJson.has("model_reasoning_effort"));
                assertEquals("xhigh", requestJson.getAsJsonObject("reasoning").get("effort").getAsString());
                assertEquals("Bearer test-token", authorizationHeader.get());
                assertEquals(1, requestCount.get());
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(20)
    void supportsMultipleSessionsWorkersAndHistoryPersistence() throws Exception {
        var requestCount = new AtomicInteger();
        var server = startServer(requestCount, 2000, List.of(
                textResponse("First answer"),
                textResponse("Second answer")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            Path file = writeFile("chat.txt", "class Demo {}\n");
            try {
                try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                    EventThread.getInstance().start();
                    var window = harness.getWindow();

                    NemoClient.getInstance().run(window.getBufferContext(), "First question");
                    var panel = waitForPanel(window);
                    waitForThinking(panel);

                    submit(panel, ":new Review");
                    panel = waitForPanel(window);
                    waitForLine(panel, "Created session-2 (Review).");

                    submit(panel, "Second question");
                    waitForThinking(panel);

                    submit(panel, ":workers");
                    waitForLine(panel, "Workers:");
                    assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("session-1")));
                    assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("session-2")));

                    String session2Answer = waitForAnyAnswer(panel);
                    submit(panel, ":switch session-1");
                    panel = waitForPanel(window);
                    waitForAnyAnswer(panel);
                    String session1Answer = findAnswer(panel);
                    assertTrue(session1Answer != null && session2Answer != null);
                    assertFalse(session1Answer.equals(session2Answer));
                    assertTrue(List.of(session1Answer, session2Answer).contains("First answer"));
                    assertTrue(List.of(session1Answer, session2Answer).contains("Second answer"));
                }

                assertTrue(Files.isRegularFile(tempDir.resolve(".swim/nemo/sessions.json")));

                NemoClient.getInstance().resetForTests();
                EventThread.shutdownInstance();

                try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                    EventThread.getInstance().start();
                    var window = harness.getWindow();

                    NemoClient.getInstance().run(window.getBufferContext(), "");
                    var panel = waitForPanel(window);
                    String restoredSession1Answer = waitForAnyAnswer(panel);

                    submit(panel, ":conversations");
                    waitForLine(panel, "Conversations:");
                    assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("session-1")));
                    assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("session-2")));
                    assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("me> :conversations")));

                    submit(panel, ":switch session-2");
                    panel = waitForPanel(window);
                    String restoredSession2Answer = waitForAnyAnswer(panel);
                    assertFalse(restoredSession1Answer.equals(restoredSession2Answer));
                    assertTrue(List.of(restoredSession1Answer, restoredSession2Answer).contains("First answer"));
                    assertTrue(List.of(restoredSession1Answer, restoredSession2Answer).contains("Second answer"));
                }
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(20)
    void toolTranscriptEntriesPersistButAreExcludedFromPrompt() throws Exception {
        var requestCount = new AtomicInteger();
        var requestBody = new AtomicReference<>("");
        var server = startServer(requestCount, requestBody, List.of(textResponse("Follow-up answer")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            Path configDir = tempDir.resolve(".swim");
            Files.createDirectories(configDir.resolve("nemo"));
            Files.writeString(configDir.resolve("nemo/sessions.json"),
                    """
                            {
                              "next_session_number": 2,
                              "active_session_id": "session-1",
                              "workspace_sessions": {
                                "%s": "session-1"
                              },
                              "overlay_sessions": {
                                "%s": "session-1"
                              },
                              "sessions": [
                                {
                                  "id": "session-1",
                                  "title": "Session 1",
                                  "workspace_root": "%s",
                                  "created_at_millis": 1,
                                  "updated_at_millis": 2,
                                  "turns": [
                                    { "speaker": "me", "text": "Earlier question", "include_in_prompt": true },
                                    { "speaker": "tool", "text": "list_files: path=.", "include_in_prompt": false },
                                    { "speaker": "nemo", "text": "Earlier answer", "include_in_prompt": true }
                                  ]
                                }
                              ]
                            }
                            """.formatted(tempDir.toAbsolutePath(), tempDir.toAbsolutePath(), tempDir.toAbsolutePath()));
            Path file = writeFile("chat.txt", "class Demo {}\n");
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Follow up");
                var panel = waitForPanel(window);
                waitForLine(panel, "tool> list_files: path=.");
                waitForLine(panel, "nemo> Follow-up answer");

                String body = requestBody.get();
                assertTrue(body.contains("Earlier question"));
                assertTrue(body.contains("Earlier answer"));
                assertTrue(body.contains("Follow up"));
                assertFalse(body.contains("list_files: path=."));
                assertFalse(body.contains("tool>"));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }


    @Test
    @Timeout(15)
    void restoresPersistedHistoryImmediatelyWhenOpeningPane() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), "");
        Files.writeString(configDir.resolve("nemo/sessions.json"),
                """
                        {
                          "next_session_number": 2,
                          "active_session_id": "session-1",
                          "workspace_sessions": {
                            "%s": "session-1"
                          },
                          "overlay_sessions": {
                            "%s": "session-1"
                          },
                          "sessions": [
                            {
                              "id": "session-1",
                              "title": "Session 1",
                              "workspace_root": "%s",
                              "created_at_millis": 1,
                              "updated_at_millis": 2,
                              "turns": [
                                { "speaker": "me", "text": "Earlier question", "include_in_prompt": true },
                                { "speaker": "nemo", "text": "Earlier answer", "include_in_prompt": true }
                              ]
                            }
                          ]
                        }
                        """.formatted(tempDir.toAbsolutePath(), tempDir.toAbsolutePath(), tempDir.toAbsolutePath()));
        Path file = writeFile("chat.txt", "class Demo {}\n");
        try {
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);
                var transcript = displayLines(panel);
                assertTrue(transcript.stream().anyMatch(line -> line.contains("me> Earlier question")));
                assertTrue(transcript.stream().anyMatch(line -> line.contains("nemo> Earlier answer")));
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(20)
    void openingPaneDoesNotRewritePersistedFailureHistory() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), "");
        String originalState = """
                {
                  "next_session_number": 2,
                  "active_session_id": "session-1",
                  "workspace_sessions": {
                    "%s": "session-1"
                  },
                  "overlay_sessions": {
                    "%s": "session-1"
                  },
                  "daily_token_usage": {},
                  "sessions": [
                    {
                      "id": "session-1",
                      "title": "Session 1",
                      "workspace_root": "%s",
                      "created_at_millis": 1,
                      "updated_at_millis": 2,
                      "account": "default",
                      "account_format": 2,
                      "turns": [
                        { "speaker": "me", "text": "Earlier question", "include_in_prompt": true },
                        { "speaker": "nemo", "text": "Nemo failed: {\\n  \\"code\\" : \\"InvalidParameter\\"\\n}", "include_in_prompt": false }
                      ]
                    }
                  ]
                }
                """.formatted(tempDir.toAbsolutePath(), tempDir.toAbsolutePath(), tempDir.toAbsolutePath());
        Files.writeString(configDir.resolve("nemo/sessions.json"), originalState);
        Path file = writeFile("chat.txt", "class Demo {}\n");
        try {
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);
                var transcript = displayLines(panel);
                assertTrue(transcript.stream().anyMatch(line -> line.contains("me> Earlier question")));
                assertTrue(transcript.stream().anyMatch(line -> line.contains("Nemo failed:")));
            }
            assertEquals(
                    JsonParser.parseString(originalState),
                    JsonParser.parseString(Files.readString(configDir.resolve("nemo/sessions.json"))));
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(20)
    void failureNotesAreNotReplayedAfterReopen() throws Exception {
        var requestCount = new AtomicInteger();
        var server = startErrorServer(requestCount, """
                {
                  "error": {
                    "code": "InvalidParameter",
                    "message": "Invalid request parameter"
                  }
                }
                """);
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            Path file = writeFile("chat.txt", "class Demo {}\n");
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Hello");
                var panel = waitForPanel(window);
                waitForLine(panel, "Nemo failed:");

                window.hidePanel();
                NemoClient.getInstance().run(window.getBufferContext(), "");
                panel = waitForPanel(window);
                Thread.sleep(100);
                var transcript = displayLines(panel);
                assertTrue(transcript.stream().anyMatch(line -> line.contains("me> Hello")));
                assertFalse(transcript.stream().anyMatch(line -> line.contains("Nemo failed:")));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
            assertEquals(1, requestCount.get());
            assertFalse(Files.readString(tempDir.resolve(".swim/nemo/sessions.json")).contains("Nemo failed:"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(20)
    void failedWorkersRemainVisibleAsStuckInWorkerList() throws Exception {
        var requestCount = new AtomicInteger();
        var server = startErrorServer(requestCount, """
                {
                  "error": {
                    "code": "Timeout",
                    "message": "request timed out"
                  }
                }
                """);
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "Hello");
                var panel = waitForPanel(window);
                waitForLine(panel, "Nemo failed:");

                submit(panel, ":workers");
                waitForLine(panel, "Workers:");
                var transcript = displayLines(panel);
                assertTrue(transcript.stream().anyMatch(line -> line.contains("session-1 | Session 1 | stuck")));
                assertTrue(transcript.stream().anyMatch(line -> line.contains("request timed out")));
                var workerToolConfiguration = NemoClient.Configuration.builder()
                        .workspaceRoot(tempDir)
                        .build();
                String status = NemoClient.executeTool(workerToolConfiguration, window.getBufferContext(),
                        new NemoClient.ToolCall("status", "worker_status", json(Map.of("session_id", "session-1"))));
                assertTrue(status.contains("session-1 | Session 1 | stuck"));
                assertTrue(status.contains("request timed out"));

                submit(panel, ":abort session-1");
                waitForLine(panel, "*aborted*");
                submit(panel, ":workers");
                waitForLine(panel, "No Nemo workers running.");
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
            assertEquals(1, requestCount.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(20)
    void listsAndAbortsWorkersAcrossSessions() throws Exception {
        var requestCount = new AtomicInteger();
        var server = startServer(requestCount, 3000, List.of(
                textResponse("First answer"),
                textResponse("Second answer")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("chat.txt", "class Demo {}\n"), 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "First question");
                var panel = waitForPanel(window);
                waitForThinking(panel);

                submit(panel, ":new Review");
                panel = waitForPanel(window);
                waitForLine(panel, "Created session-2 (Review).");

                submit(panel, "Second question");
                waitForThinking(panel);

                submit(panel, ":workers");
                waitForLine(panel, "Workers:");
                assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("session-1")));
                assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("session-2")));

                submit(panel, ":abort all");
                waitForLine(panel, "Aborted 2 workers.");
                submit(panel, ":workers");
                waitForLine(panel, "No Nemo workers running.");

                Thread.sleep(3500);
                var transcript = displayLines(panel);
                assertFalse(transcript.stream().anyMatch(line -> line.contains("First answer")));
                assertFalse(transcript.stream().anyMatch(line -> line.contains("Second answer")));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void renamesAndDeletesSessionsAndPersistsMetadata() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), "");
        Path file = writeFile("chat.txt", "class Demo {}\n");
        try {
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);

                submit(panel, ":new Review");
                panel = waitForPanel(window);
                waitForLine(panel, "Created session-2 (Review).");

                submit(panel, ":rename Review Session");
                panel = waitForPanel(window);
                waitForLine(panel, "Renamed session-2 to Review Session.");

                submit(panel, ":delete session-1");
                waitForLine(panel, "Deleted session-1.");

                submit(panel, ":conversations");
                waitForLine(panel, "Conversations:");
                var transcript = displayLines(panel);
                assertFalse(transcript.stream().anyMatch(line -> line.contains("session-1 |")));
                assertTrue(transcript.stream().anyMatch(line -> line.contains("session-2 | Review Session")));
            }

            NemoClient.getInstance().resetForTests();
            EventThread.shutdownInstance();

            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);

                submit(panel, ":conversations");
                waitForLine(panel, "Conversations:");
                var transcript = displayLines(panel);
                assertFalse(transcript.stream().anyMatch(line -> line.contains("session-1 |")));
                assertTrue(transcript.stream().anyMatch(line -> line.contains("session-2 | Review Session")));
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(15)
    void resetClearsCurrentSessionWithoutDeletingIt() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), """
                {
                  "provider": "openai",
                  "apiKey": ""
                }
                """);
        Path file = writeFile("reset.txt", "class Demo {}\n");
        try {
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);

                submit(panel, "hello nemo");
                waitForLine(panel, "Set api_key in");

                submit(panel, ":reset");
                waitForNoLine(panel, "hello nemo");
                waitForNoLine(panel, "Set api_key in");

                submit(panel, ":conversations");
                waitForLine(panel, "Conversations:");
                assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("session-1")));
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(15)
    void clearClearsCurrentConversationWithoutDeletingIt() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), """
                {
                  "provider": "openai",
                  "apiKey": ""
                }
                """);
        Path file = writeFile("clear.txt", "class Demo {}\n");
        try {
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);

                submit(panel, "hello nemo");
                waitForLine(panel, "Set api_key in");

                submit(panel, ":clear");
                waitForNoLine(panel, "hello nemo");
                waitForNoLine(panel, "Set api_key in");
                waitForNoLine(panel, "me> :clear");

                submit(panel, ":conversations");
                waitForLine(panel, "Conversations:");
                assertTrue(displayLines(panel).stream().anyMatch(line -> line.contains("session-1")));
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(15)
    void clearRemovesTheActiveGoalFromFutureRequests() throws Exception {
        var requestBody = new AtomicReference<>("");
        var server = startServer(new AtomicInteger(), requestBody, List.of(textResponse("Fresh answer")));
        try {
            writeConfig(server);
            String originalUserHome = switchToTempUserHome();
            try (var harness = HeadlessWindowHarness.create(writeFile("clear-goal.txt", "class Demo {}\n"), 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);
                submit(panel, ":goal Investigate the old project");
                waitForLine(panel, "Active goal set: Investigate the old project");

                submit(panel, ":clear");
                waitForNoLine(panel, "Investigate the old project");
                submit(panel, "Start fresh in this project.");
                waitForLine(panel, "Fresh answer");

                assertFalse(requestBody.get().contains("Investigate the old project"));
                assertFalse(Files.readString(tempDir.resolve(".swim/nemo/sessions.json"))
                        .contains("Investigate the old project"));
            } finally {
                System.setProperty("user.home", originalUserHome);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void serverSessionCommandsAreNotNemoChatCommands() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), """
                {
                  "provider": "openai",
                  "apiKey": ""
                }
                """);
        Path file = writeFile("session-command.txt", "class Demo {}\n");
        try {
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);

                submit(panel, ":sessions");
                waitForLine(panel, "Unknown command: :sessions");
                waitForNoLine(panel, "SWIM server sessions:");

                submit(panel, ":session scratch");
                waitForLine(panel, "Unknown command: :session scratch");
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(15)
    void shellCommandsListAndDeleteAsyncShells() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), """
                {
                  "provider": "openai",
                  "apiKey": ""
                }
                """);
        Path file = writeFile("shells.txt", "class Demo {}\n");
        try {
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();
                var shellConfig = NemoClient.Configuration.builder()
                        .workspaceRoot(tempDir)
                        .toolCommandPolicy("trusted")
                        .toolOsSandbox("disabled")
                        .build();

                String started = NemoClient.executeTool(shellConfig, window.getBufferContext(),
                        new NemoClient.ToolCall("shell-start", "shell_start", json(Map.of(
                                "command", "printf chat-shell; sleep 0.5; printf done"))));
                String shellId = shellIdFromOutput(started);

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);

                submit(panel, ":shells");
                waitForLine(panel, "Shells:");
                waitForLine(panel, shellId);
                waitForLine(panel, "chat-shell");

                submit(panel, ":shell_delete " + shellId);
                waitForLine(panel, "deleted: " + shellId);

                submit(panel, ":shells");
                waitForLine(panel, "No Nemo shells.");
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(15)
    void permissionsCommandShowsAndChangesSessionPermissionMode() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), "");
        Path file = writeFile("permissions.txt", "class Demo {}\n");
        try {
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);

                submit(panel, ":permissions");
                waitForLine(panel, "mode: workspace-write");

                submit(panel, ":permissions read-only");
                waitForLine(panel, "mode: read-only");

                submit(panel, ":permissions unsupported");
                waitForLine(panel, "Usage: :permissions read-only|workspace-write|full-access");
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(15)
    void grantCommandAddsAndRemovesRecursiveDirectoryAccess() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), "");
        Path file = writeFile("grant-command.txt", "class Demo {}\n");
        try {
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);

                submit(panel, ":grant ..");
                waitForLine(panel, "Granted recursive read/write access to " + tempDir.getParent());

                submit(panel, ":grants");
                waitForLine(panel, tempDir.getParent().toString());

                submit(panel, ":ungrant ..");
                waitForLine(panel, "Removed 1 directory access grant.");
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(15)
    void modelPickerDiscoversCapabilitiesAndAppliesBothChoicesAtomically() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), """
                model=gpt-5.6-terra
                model_options=gpt-5.6-terra,gpt-5.6-sol
                reasoning_effort=medium
                reasoning_effort_options=low,medium,high
                """);
        Path file = writeFile("model-options.txt", "class Demo {}\n");
        try {
            try (var harness = HeadlessWindowHarness.create(file, 80, 18)) {
                EventThread.getInstance().start();
                var window = harness.getWindow();

                NemoClient.getInstance().run(window.getBufferContext(), "");
                var panel = waitForPanel(window);

                var calls = new AtomicInteger();
                NemoClient.getInstance().setModelCatalogLoaderForTests(config -> {
                    calls.incrementAndGet();
                    return List.of(new NemoModelCatalog.Model("new-model", "New model", List.of(
                        new NemoModelCatalog.Effort("low", "fast"),
                        new NemoModelCatalog.Effort("new-effort", "new capability")), "new-effort"));
                });
                submit(panel, ":model");
                waitForMenu(panel, "Model · 1/2");
                assertEquals("New model", panel.getCommandMenuState().selectedMatch().displayLabel());
                dispatch(panel, new KeyStroke(KeyType.Enter));
                assertTrue(panel.getCommandMenuState().title().startsWith("Reasoning · 2/2"));
                assertEquals(2, panel.getCommandMenuState().matches().size());
                assertEquals("new-effort (default)", panel.getCommandMenuState().selectedMatch().displayLabel());
                assertFalse(displayLines(panel).stream().anyMatch(line -> line.contains("Using model: new-model")));
                dispatch(panel, new KeyStroke(KeyType.Escape));
                assertFalse(displayLines(panel).stream().anyMatch(line -> line.contains("Using model: new-model")));

                submit(panel, ":reasoning"); // compatibility alias, same two-step picker
                waitForMenu(panel, "Model · 1/2");
                dispatch(panel, new KeyStroke(KeyType.Enter));
                dispatch(panel, new KeyStroke(KeyType.Enter));
                waitForLine(panel, "Using model: new-model; reasoning: new-effort.");
                assertEquals(2, calls.get());
                String sessions = Files.readString(tempDir.resolve(".swim/nemo/sessions.json"));
                assertTrue(sessions.contains("new-model"));
                assertTrue(sessions.contains("new-effort"));
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @Timeout(30)
    void accountPickerKeepsHistoryAndSwitchesCredentialsAtomically() throws Exception {
        String originalHome = switchToTempUserHome();
        var firstCount = new AtomicInteger();
        var secondCount = new AtomicInteger();
        var firstBody = new AtomicReference<String>("");
        var secondBody = new AtomicReference<String>("");
        var secondAuth = new AtomicReference<String>("");
        var first = startResponsesServer(firstCount, firstBody, List.of(responsesTextResponse("Original answer")));
        var second = startResponsesServer("/responses", secondCount, secondBody, secondAuth,
                List.of(responsesTextResponse("Research answer")));
        Path config = tempDir.resolve(".swim/nemo/nemo.conf");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "account.default.provider=responses\naccount.default.api_key=first-secret\naccount.default.model=first-model\naccount.default.base_url=http://localhost:"
                + first.getAddress().getPort() + "\n");
        Files.writeString(config, Files.readString(config)
                + "account.research.provider=responses\naccount.research.api_key=second-secret\naccount.research.model=second-model\naccount.research.base_url=http://localhost:"
                + second.getAddress().getPort() + "\n");
        try (var harness = HeadlessWindowHarness.create(writeFile("accounts.txt", "synthetic context"), 100, 24)) {
            EventThread.getInstance().start();
            var window = harness.getWindow();
            var client = NemoClient.getInstance();
            client.run(window.getBufferContext(), "Original question");
            var panel = waitForPanel(window);
            waitForLine(panel, "Original answer");
            String id = client.conversationIdForPanel(panel);
            var conversations = (Map<?, ?>) HeadlessWindowHarness.getField(client, "_conversations");
            Object conversation = conversations.get(id);
            client.setModelCatalogLoaderForTests(connection -> List.of(new NemoModelCatalog.Model(
                    connection.model(), connection.model(), List.of(), "")));
            submit(panel, ":account");
            waitForMenu(panel, "Account");
            dispatch(panel, new KeyStroke(KeyType.Escape));
            submit(panel, ":account research");
            waitForMenu(panel, "Model · 1/2");
            dispatch(panel, new KeyStroke(KeyType.Enter));
            dispatch(panel, new KeyStroke(KeyType.Escape));
            assertEquals("default", HeadlessWindowHarness.getField(conversation, "_account"));
            submit(panel, ":account research");
            waitForMenu(panel, "Model · 1/2");
            dispatch(panel, new KeyStroke(KeyType.Enter));
            dispatch(panel, new KeyStroke(KeyType.Enter));
            waitForLine(panel, "Using account: research");
            assertEquals(id, client.conversationIdForPanel(panel));
            assertEquals(1, conversations.size());
            client.run(window.getBufferContext(), ""); // rebinding must retain the selected account
            submit(panel, "Follow-up question");
            waitForLine(panel, "Research answer");
            assertEquals("Bearer second-secret", secondAuth.get());
            assertTrue(secondBody.get().contains("Original question"));
            assertTrue(secondBody.get().contains("Original answer"));
            assertTrue(secondBody.get().contains("Follow-up question"));
            assertTrue(secondBody.get().contains("second-model"));
            assertEquals(1, firstCount.get());
            assertEquals(1, secondCount.get());
            String saved = Files.readString(config.getParent().resolve("sessions.json"));
            assertTrue(saved.contains("research"));
            assertFalse(saved.contains("first-secret"));
            assertFalse(saved.contains("second-secret"));
            assertFalse(displayLines(panel).toString().contains("second-secret"));
            String profileText = Files.readString(config);
            Files.writeString(config, profileText.lines().filter(line -> !line.startsWith("account.research."))
                    .collect(java.util.stream.Collectors.joining("\n")));
            client.restoreConversationPanel(id, window.getBufferContext());
            submit(panel, "Do not route this through the default account");
            waitForLine(panel, "Selected account is unavailable");
            assertEquals(1, firstCount.get());
            assertEquals(1, secondCount.get());
            Files.writeString(config, profileText);
            submit(panel, ":account default");
            waitForMenu(panel, "Model · 1/2");
            dispatch(panel, new KeyStroke(KeyType.Enter));
            dispatch(panel, new KeyStroke(KeyType.Enter));
            waitForLine(panel, "Using account: default");
            assertEquals("first-secret", ((NemoClient.Configuration)
                    HeadlessWindowHarness.getField(conversation, "_configuration")).apiKey());
        } finally {
            first.stop(0);
            second.stop(0);
            System.setProperty("user.home", originalHome);
        }
    }

    @Test
    void accountPickerCannotBeOpenedByEditorControl() throws Exception {
        String originalHome = switchToTempUserHome();
        Path config = tempDir.resolve(".swim/nemo/nemo.conf");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "provider=responses\napi_key=synthetic-private-key\n");
        try (var harness = HeadlessWindowHarness.create(writeFile("account-policy.txt", "project context"), 80, 18)) {
            EventThread.getInstance().start();
            var client = NemoClient.getInstance();
            var window = harness.getWindow();
            client.run(window.getBufferContext(), "");
            var panel = waitForPanel(window);
            var conversations = (Map<?, ?>) HeadlessWindowHarness.getField(client, "_conversations");
            Object conversation = conversations.get(client.conversationIdForPanel(panel));
            var handler = NemoClient.class.getDeclaredMethod("handleAccountCommand", conversation.getClass(), String.class);
            handler.setAccessible(true);
            var drive = window.getClass().getDeclaredField("_editorDriveInputActive");
            drive.setAccessible(true);
            drive.setBoolean(window, true);
            try {
                handler.invoke(client, conversation, "research");
                assertEquals("default", HeadlessWindowHarness.getField(conversation, "_account"));
                assertNull(HeadlessWindowHarness.getField(conversation, "_modelCatalogWorker"));
                assertFalse(panel.getCommandMenuState().visible());
                assertFalse(displayLines(panel).toString().contains("synthetic-private-key"));
            } finally {
                drive.setBoolean(window, false);
            }
        } finally {
            System.setProperty("user.home", originalHome);
        }
    }

    private void waitForMenu(ChatPanelView panel, String title) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (panel.getCommandMenuState().title().startsWith(title)) return;
            Thread.sleep(20);
        }
        throw new AssertionError("Timed out waiting for menu: " + title);
    }

    @Test
    void modelPickerFailureOffersExplicitDefaultAndDoesNotRestoreOldEffort() throws Exception {
        String originalUserHome = switchToTempUserHome();
        Path config = tempDir.resolve(".swim/nemo/nemo.conf");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "provider=chatgpt\nmodel=current-model\nreasoning_effort=high\n");
        try (var harness = HeadlessWindowHarness.create(writeFile("fallback.txt", "text"), 80, 18)) {
            EventThread.getInstance().start();
            var window = harness.getWindow();
            var client = NemoClient.getInstance();
            client.run(window.getBufferContext(), "");
            var panel = waitForPanel(window);
            client.setModelCatalogLoaderForTests(ignored -> { throw new IOException("secret-test-marker"); });
            submit(panel, ":model");
            waitForMenu(panel, "Model · 1/2");
            assertTrue(panel.getCommandMenuState().title().contains("Discovery unavailable"));
            assertFalse(panel.getCommandMenuState().title().contains("secret-test-marker"));
            dispatch(panel, new KeyStroke(KeyType.Enter));
            assertEquals(List.of("Provider default"), panel.getCommandMenuState().matches().stream()
                .map(org.fisk.swim.ui.CommandView.CommandSpec::displayLabel).toList());
            dispatch(panel, new KeyStroke(KeyType.Enter));
            waitForLine(panel, "reasoning: provider default");
            client.run(window.getBufferContext(), "");
            var conversations = (Map<?, ?>) HeadlessWindowHarness.getField(client, "_conversations");
            var conversation = conversations.get(client.conversationIdForPanel(panel));
            var configuration = (NemoClient.Configuration) HeadlessWindowHarness.getField(conversation, "_configuration");
            assertEquals("", configuration.reasoningEffort());
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    private HttpServer startServer(AtomicInteger requestCount, List<JsonObject> responses) throws IOException {
        return startServer(requestCount, 0, responses);
    }

    private HttpServer startServer(AtomicInteger requestCount, AtomicReference<String> requestBody, List<JsonObject> responses)
            throws IOException {
        return startServer(requestCount, requestBody, 0, responses);
    }

    private HttpServer startServer(AtomicInteger requestCount, long responseDelayMillis, List<JsonObject> responses) throws IOException {
        return startServer(requestCount, new AtomicReference<>(""), responseDelayMillis, responses);
    }

    private HttpServer startServer(AtomicInteger requestCount, List<Long> responseDelayMillis, List<JsonObject> responses)
            throws IOException {
        return startServer(requestCount, new AtomicReference<>(""), responseDelayMillis, responses);
    }

    private HttpServer startServer(AtomicInteger requestCount, AtomicReference<String> requestBody, long responseDelayMillis,
            List<JsonObject> responses) throws IOException {
        return startServer(requestCount, requestBody, List.of(responseDelayMillis), responses);
    }

    private HttpServer startServer(AtomicInteger requestCount, AtomicReference<String> requestBody,
            List<Long> responseDelayMillis, List<JsonObject> responses) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/chat/completions",
                exchange -> handleResponse(exchange, requestCount, requestBody, responseDelayMillis, responses));
        server.start();
        return server;
    }

    private HttpServer startZaiServer(AtomicInteger requestCount, AtomicReference<String> requestBody,
            List<JsonObject> responses) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/api/paas/v4/chat/completions",
                exchange -> handleResponse(exchange, requestCount, requestBody, 0, responses));
        server.start();
        return server;
    }

    private HttpServer startGeminiServer(AtomicInteger requestCount, AtomicReference<String> requestBody,
            AtomicReference<String> requestPath, AtomicReference<String> apiKeyHeader, List<JsonObject> responses)
            throws IOException {
        return startGeminiServer(requestCount, requestBody, requestPath, apiKeyHeader, null, responses);
    }

    private HttpServer startGeminiServer(AtomicInteger requestCount, AtomicReference<String> requestBody,
            AtomicReference<String> requestPath, AtomicReference<String> apiKeyHeader, List<String> requestBodies,
            List<JsonObject> responses) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/models/gemini-2.5-flash:generateContent", exchange -> {
            requestPath.set(exchange.getRequestURI().getPath());
            apiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            handleResponse(exchange, requestCount, requestBody, 0, requestBodies, responses);
        });
        server.start();
        return server;
    }

    private HttpServer startResponsesServer(AtomicInteger requestCount, AtomicReference<String> requestBody,
            List<JsonObject> responses) throws IOException {
        return startResponsesServer("/responses", requestCount, requestBody, responses);
    }

    private HttpServer startResponsesServer(String path, AtomicInteger requestCount, AtomicReference<String> requestBody,
            List<JsonObject> responses) throws IOException {
        return startResponsesServer(path, requestCount, requestBody, new AtomicReference<>(""), responses);
    }

    private HttpServer startResponsesServer(String path, AtomicInteger requestCount, AtomicReference<String> requestBody,
            AtomicReference<String> authorizationHeader, List<JsonObject> responses) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext(path, exchange -> {
            authorizationHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            handleResponsesStream(exchange, requestCount, requestBody, responses);
        });
        server.start();
        return server;
    }

    private HttpServer startDelegationServer(AtomicInteger requestCount) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/chat/completions", exchange -> {
            requestCount.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonObject response;
            if (body.contains("You are a Nemo sub-agent delegated")) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                response = textResponse("Sub-agent completed.");
            } else if (body.contains("Started sub-agent worker")) {
                response = textResponse("Parent saw delegated start.");
            } else {
                response = toolCallResponse("call_delegate", "delegate_task",
                        "{\"title\":\"Docs\",\"task\":\"Inspect chat.txt and summarize it.\",\"focus_paths\":[\"chat.txt\"]}");
            }
            byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private HttpServer startSubAgentApprovalServer(AtomicInteger requestCount, String commandArguments) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/chat/completions", exchange -> {
            requestCount.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonObject response;
            if (body.contains("tool_call_id") && body.contains("call_subagent_command")) {
                response = textResponse("Sub-agent command approved.");
            } else if (body.contains("You are a Nemo sub-agent delegated")) {
                response = toolCallResponse("call_subagent_command", "run_command", commandArguments);
            } else if (body.contains("Started sub-agent worker")) {
                response = textResponse("Parent saw delegated start.");
            } else {
                response = toolCallResponse("call_delegate", "delegate_task",
                        "{\"title\":\"Build\",\"task\":\"Run the requested command and report the result.\"}");
            }
            byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private HttpServer startValidatingServer(AtomicInteger requestCount, AtomicReference<String> requestBody,
            List<JsonObject> responses) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/chat/completions", exchange -> {
            int requestIndex = requestCount.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requestBody.set(body);
            JsonObject request = JsonParser.parseString(body).getAsJsonObject();
            var allowed = new LinkedHashSet<>(List.of(
                    "model",
                    "messages",
                    "tools",
                    "stream",
                    "stream_options",
                    "temperature",
                    "top_p",
                    "max_tokens",
                    "max_completion_tokens",
                    "tool_choice",
                    "parallel_tool_calls",
                    "response_format",
                    "stop",
                    "presence_penalty",
                    "frequency_penalty",
                    "logit_bias",
                    "user",
                    "seed",
                    "reasoning_effort"));
            for (var entry : request.entrySet()) {
                if (!allowed.contains(entry.getKey())) {
                    byte[] error = """
                            {
                              "error": {
                                "code": "InvalidParameter",
                                "message": "Invalid request parameter"
                              }
                            }
                            """.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(400, error.length);
                    try (OutputStream output = exchange.getResponseBody()) {
                        output.write(error);
                    }
                    return;
                }
            }
            JsonObject response = responses.get(Math.min(requestIndex - 1, responses.size() - 1));
            byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private HttpServer startErrorServer(AtomicInteger requestCount, String errorBody) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/chat/completions", exchange -> {
            requestCount.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = errorBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private void handleResponse(HttpExchange exchange, AtomicInteger requestCount, AtomicReference<String> requestBody,
            long responseDelayMillis, List<JsonObject> responses) throws IOException {
        handleResponse(exchange, requestCount, requestBody, responseDelayMillis, null, responses);
    }

    private void handleResponse(HttpExchange exchange, AtomicInteger requestCount, AtomicReference<String> requestBody,
            List<Long> responseDelayMillis, List<JsonObject> responses) throws IOException {
        handleResponse(exchange, requestCount, requestBody, responseDelayMillis, null, responses);
    }

    private void handleResponse(HttpExchange exchange, AtomicInteger requestCount, AtomicReference<String> requestBody,
            long responseDelayMillis, List<String> requestBodies, List<JsonObject> responses) throws IOException {
        handleResponse(exchange, requestCount, requestBody, List.of(responseDelayMillis), requestBodies, responses);
    }

    private void handleResponse(HttpExchange exchange, AtomicInteger requestCount, AtomicReference<String> requestBody,
            List<Long> responseDelayMillis, List<String> requestBodies, List<JsonObject> responses) throws IOException {
        int requestIndex = requestCount.incrementAndGet();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requestBody.set(body);
        if (requestBodies != null) {
            requestBodies.add(body);
        }
        JsonObject response = responses.get(Math.min(requestIndex - 1, responses.size() - 1));
        long delayMillis = responseDelayMillis.get(Math.min(requestIndex - 1, responseDelayMillis.size() - 1));
        if (delayMillis > 0) {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private void handleResponsesStream(HttpExchange exchange, AtomicInteger requestCount,
            AtomicReference<String> requestBody, List<JsonObject> responses) throws IOException {
        int requestIndex = requestCount.incrementAndGet();
        requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        JsonObject response = responses.get(Math.min(requestIndex - 1, responses.size() - 1));
        JsonArray responseOutput = response.has("output") && response.get("output").isJsonArray()
                ? response.getAsJsonArray("output")
                : new JsonArray();
        JsonObject completedResponse = response.deepCopy();
        completedResponse.add("error", JsonNull.INSTANCE);
        completedResponse.add("output", new JsonArray());
        JsonObject itemEvent = new JsonObject();
        itemEvent.addProperty("type", "response.output_item.done");
        if (!responseOutput.isEmpty() && responseOutput.get(0).isJsonObject()) {
            itemEvent.add("item", responseOutput.get(0).getAsJsonObject());
        }
        JsonObject completedEvent = new JsonObject();
        completedEvent.addProperty("type", "response.completed");
        completedEvent.add("response", completedResponse);
        byte[] bytes = ("event: response.output_item.done\ndata: " + itemEvent
                + "\n\nevent: response.completed\ndata: " + completedEvent + "\n\n")
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static JsonObject toolCallResponse(String callId, String toolName, String arguments) {
        JsonObject response = new JsonObject();
        response.addProperty("id", "chatcmpl-tool");
        response.addProperty("object", "chat.completion");
        response.addProperty("created", 1);
        response.addProperty("model", "gpt-5.4");
        JsonArray choices = new JsonArray();
        JsonObject choice = new JsonObject();
        choice.addProperty("index", 0);
        JsonObject message = new JsonObject();
        message.addProperty("role", "assistant");
        message.add("content", com.google.gson.JsonNull.INSTANCE);
        JsonArray toolCalls = new JsonArray();
        JsonObject toolCall = new JsonObject();
        toolCall.addProperty("id", callId);
        toolCall.addProperty("type", "function");
        JsonObject function = new JsonObject();
        function.addProperty("name", toolName);
        function.addProperty("arguments", arguments);
        toolCall.add("function", function);
        toolCalls.add(toolCall);
        message.add("tool_calls", toolCalls);
        choice.add("message", message);
        choice.addProperty("finish_reason", "tool_calls");
        choices.add(choice);
        response.add("choices", choices);
        response.add("usage", usage(5000, 100));
        return response;
    }

    private static JsonObject writeFileResponse(String path, String content) {
        JsonObject response = new JsonObject();
        response.addProperty("id", "chatcmpl-write");
        response.addProperty("object", "chat.completion");
        response.addProperty("created", 1);
        response.addProperty("model", "gpt-5.4");
        JsonArray choices = new JsonArray();
        JsonObject choice = new JsonObject();
        choice.addProperty("index", 0);
        JsonObject message = new JsonObject();
        message.addProperty("role", "assistant");
        message.add("content", com.google.gson.JsonNull.INSTANCE);
        JsonArray toolCalls = new JsonArray();
        JsonObject toolCall = new JsonObject();
        toolCall.addProperty("id", "call_write");
        toolCall.addProperty("type", "function");
        JsonObject function = new JsonObject();
        function.addProperty("name", "write_file");
        function.addProperty("arguments", "{\"path\":\"" + path + "\",\"content\":\"" + content.replace("\n", "\\n").replace("\"", "\\\"") + "\"}");
        toolCall.add("function", function);
        toolCalls.add(toolCall);
        message.add("tool_calls", toolCalls);
        choice.add("message", message);
        choice.addProperty("finish_reason", "tool_calls");
        choices.add(choice);
        response.add("choices", choices);
        response.add("usage", usage(5000, 100));
        return response;
    }

    private static JsonObject textResponse(String text) {
        JsonObject response = new JsonObject();
        response.addProperty("id", "chatcmpl-text");
        response.addProperty("object", "chat.completion");
        response.addProperty("created", 1);
        response.addProperty("model", "gpt-5.4");
        JsonArray choices = new JsonArray();
        JsonObject choice = new JsonObject();
        choice.addProperty("index", 0);
        JsonObject message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", text);
        choice.add("message", message);
        choice.addProperty("finish_reason", "stop");
        choices.add(choice);
        response.add("choices", choices);
        response.add("usage", usage(5000, 100));
        return response;
    }

    private static JsonObject geminiTextResponse(String text) {
        JsonObject response = new JsonObject();
        response.addProperty("responseId", "gemini-text");
        response.addProperty("modelVersion", "gemini-2.5-flash");
        JsonArray candidates = new JsonArray();
        JsonObject candidate = new JsonObject();
        JsonObject content = new JsonObject();
        content.addProperty("role", "model");
        JsonArray parts = new JsonArray();
        JsonObject part = new JsonObject();
        part.addProperty("text", text);
        parts.add(part);
        content.add("parts", parts);
        candidate.add("content", content);
        candidate.addProperty("finishReason", "STOP");
        candidates.add(candidate);
        response.add("candidates", candidates);
        JsonObject usageMetadata = new JsonObject();
        usageMetadata.addProperty("promptTokenCount", 5000);
        usageMetadata.addProperty("candidatesTokenCount", 100);
        usageMetadata.addProperty("totalTokenCount", 5100);
        response.add("usageMetadata", usageMetadata);
        return response;
    }

    private static JsonObject geminiToolCallResponse(String callId, String toolName, JsonObject arguments,
            String thoughtSignature) {
        JsonObject response = new JsonObject();
        response.addProperty("responseId", "gemini-tool");
        response.addProperty("modelVersion", "gemini-2.5-flash");
        JsonArray candidates = new JsonArray();
        JsonObject candidate = new JsonObject();
        JsonObject content = new JsonObject();
        content.addProperty("role", "model");
        JsonArray parts = new JsonArray();
        JsonObject part = new JsonObject();
        JsonObject functionCall = new JsonObject();
        functionCall.addProperty("id", callId);
        functionCall.addProperty("name", toolName);
        functionCall.add("args", arguments);
        part.add("functionCall", functionCall);
        part.addProperty("thoughtSignature", thoughtSignature);
        parts.add(part);
        content.add("parts", parts);
        candidate.add("content", content);
        candidate.addProperty("finishReason", "STOP");
        candidates.add(candidate);
        response.add("candidates", candidates);
        JsonObject usageMetadata = new JsonObject();
        usageMetadata.addProperty("promptTokenCount", 5000);
        usageMetadata.addProperty("candidatesTokenCount", 100);
        usageMetadata.addProperty("totalTokenCount", 5100);
        response.add("usageMetadata", usageMetadata);
        return response;
    }

    private static JsonObject responsesTextResponse(String text) {
        JsonObject response = new JsonObject();
        response.addProperty("id", "resp-text");
        response.addProperty("object", "response");
        response.addProperty("model", "gpt-5.5");
        JsonArray output = new JsonArray();
        JsonObject message = new JsonObject();
        message.addProperty("type", "message");
        message.addProperty("role", "assistant");
        JsonArray content = new JsonArray();
        JsonObject outputText = new JsonObject();
        outputText.addProperty("type", "output_text");
        outputText.addProperty("text", text);
        content.add(outputText);
        message.add("content", content);
        output.add(message);
        response.add("output", output);
        JsonObject usage = new JsonObject();
        usage.addProperty("input_tokens", 5000);
        usage.addProperty("output_tokens", 100);
        response.add("usage", usage);
        return response;
    }

    private void writeConfig(HttpServer server) throws IOException {
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), String.join("\n",
                "provider=openai-compatible",
                "api_key=test-token",
                "model=gpt-5.4",
                "base_url=http://127.0.0.1:" + server.getAddress().getPort(),
                "tool.list_files=true",
                "tool.read_file=true",
                "tool.search_files=true",
                "tool.run_command=false",
                "tool.write_file=true",
                "tool.web_search=false"));
    }

    private void writeZaiConfig(HttpServer server) throws IOException {
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), String.join("\n",
                "provider=zai",
                "api_key=test-id.12345678901234567890123456789012",
                "model=glm-5",
                "base_url=http://127.0.0.1:" + server.getAddress().getPort(),
                "reasoning_effort=xhigh",
                "tool.list_files=true",
                "tool.read_file=true",
                "tool.search_files=true",
                "tool.run_command=false",
                "tool.write_file=true",
                "tool.web_search=false"));
    }

    private void writeGeminiConfig(HttpServer server) throws IOException {
        writeGeminiConfig(server, true);
    }

    private void writeGeminiConfig(HttpServer server, boolean returnThinking) throws IOException {
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        var lines = new java.util.ArrayList<>(List.of(
                "provider=gemini",
                "api_key=gemini-token",
                "model=gemini-2.5-flash",
                "base_url=http://127.0.0.1:" + server.getAddress().getPort(),
                "reasoning_effort=xhigh",
                "max_output_tokens=1024",
                "tool.list_files=true",
                "tool.read_file=true",
                "tool.search_files=true",
                "tool.run_command=false",
                "tool.write_file=true",
                "tool.web_search=false"));
        if (returnThinking) {
            lines.add(5, "return_thinking=true");
        }
        Files.writeString(configDir.resolve("nemo/nemo.conf"), String.join("\n", lines));
    }

    private void writeApprovalConfig(HttpServer server) throws IOException {
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), String.join("\n",
                "provider=openai-compatible",
                "api_key=test-token",
                "model=gpt-5.4",
                "base_url=http://127.0.0.1:" + server.getAddress().getPort(),
                "tool.permission_mode=workspace-write",
                "tool.command_policy=restricted",
                "tool.approval_policy=on-escalation",
                "tool.os_sandbox=disabled",
                "tool.list_files=true",
                "tool.read_file=true",
                "tool.search_files=true",
                "tool.run_command=true",
                "tool.write_file=true",
                "tool.web_search=false"));
    }

    private void writeMcpConfig(HttpServer server) throws IOException {
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Files.writeString(configDir.resolve("nemo/nemo.conf"), """
                {
                  "provider": "openai-compatible",
                  "apiKey": "test-token",
                  "model": "gpt-5.4",
                  "baseUrl": "http://127.0.0.1:%d",
                  "tools": {
                    "webSearch": false
                  },
                  "mcp": {
                    "servers": {
                      "mock": {
                        "command": %s,
                        "args": ["-cp", %s, %s],
                        "timeoutSeconds": 5
                      }
                    }
                  }
                }
                """.formatted(
                server.getAddress().getPort(),
                jsonString(java.toString()),
                jsonString(System.getProperty("java.class.path")),
                jsonString(FakeMcpServer.class.getName())));
    }

    private void writeReadOnlyConfig(HttpServer server) throws IOException {
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), String.join("\n",
                "provider=openai-compatible",
                "api_key=test-token",
                "model=gpt-5.4",
                "base_url=http://127.0.0.1:" + server.getAddress().getPort(),
                "tool.permission_mode=read-only",
                "tool.list_files=true",
                "tool.read_file=true",
                "tool.search_files=true",
                "tool.run_command=true",
                "tool.write_file=true",
                "tool.apply_patch=true",
                "tool.git_status=true",
                "tool.git_diff=true",
                "tool.git_add=true",
                "tool.git_commit=true",
                "tool.web_search=false"));
    }

    private void writeResponsesConfig(HttpServer server) throws IOException {
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), String.join("\n",
                "provider=chatgpt",
                "api_key=test-token",
                "model=gpt-5.5",
                "responses_url=http://127.0.0.1:" + server.getAddress().getPort() + "/responses",
                "reasoning_effort=xhigh",
                "tool.list_files=true",
                "tool.read_file=true",
                "tool.search_files=true",
                "tool.run_command=false",
                "tool.write_file=true",
                "tool.web_search=false"));
    }

    private void writeChatGptBaseConfig(HttpServer server) throws IOException {
        Path configDir = tempDir.resolve(".swim");
        Files.createDirectories(configDir.resolve("nemo"));
        Files.writeString(configDir.resolve("nemo/nemo.conf"), String.join("\n",
                "provider=chatgpt",
                "api_key=test-token",
                "model=gpt-5.5",
                "base_url=http://127.0.0.1:" + server.getAddress().getPort() + "/backend-api/codex",
                "reasoning_effort=xhigh",
                "tool.list_files=true",
                "tool.read_file=true",
                "tool.search_files=true",
                "tool.run_command=false",
                "tool.write_file=true",
                "tool.web_search=false"));
    }

    private static JsonObject usage(int promptTokens, int completionTokens) {
        JsonObject usage = new JsonObject();
        usage.addProperty("prompt_tokens", promptTokens);
        usage.addProperty("completion_tokens", completionTokens);
        usage.addProperty("total_tokens", promptTokens + completionTokens);
        return usage;
    }

    private static JsonObject json(Map<String, ?> values) {
        return JsonParser.parseString(new com.google.gson.Gson().toJson(values)).getAsJsonObject();
    }

    private static JsonObject findGeminiPart(JsonObject request, String memberName) {
        JsonArray contents = request.getAsJsonArray("contents");
        for (int contentIndex = 0; contentIndex < contents.size(); contentIndex++) {
            JsonObject content = contents.get(contentIndex).getAsJsonObject();
            JsonArray parts = content.getAsJsonArray("parts");
            for (int partIndex = 0; partIndex < parts.size(); partIndex++) {
                JsonObject part = parts.get(partIndex).getAsJsonObject();
                if (part.has(memberName)) {
                    return part;
                }
            }
        }
        throw new AssertionError("No Gemini part contained " + memberName);
    }

    private static String jsonString(String value) {
        return new com.google.gson.Gson().toJson(value);
    }

    private String switchToTempUserHome() {
        String originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        NemoClient.getInstance().resetForTests();
        return originalUserHome;
    }

    private ChatPanelView waitForPanel(org.fisk.swim.ui.Window window) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Object panel = HeadlessWindowHarness.getField(window, "_panelView");
            if (panel instanceof ChatPanelView chatPanelView) {
                return chatPanelView;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for Nemo chat panel");
    }

    private void waitForLine(ChatPanelView panel, String expected) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            List<String> lines = displayLines(panel);
            if (lines.stream().anyMatch(line -> line.contains(expected))) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for line: " + expected + "\nCurrent lines: " + displayLines(panel));
    }

    private void waitForNoLine(ChatPanelView panel, String unwanted) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            List<String> lines = displayLines(panel);
            if (lines.stream().noneMatch(line -> line.contains(unwanted))) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for line to disappear: " + unwanted + "\nCurrent lines: " + displayLines(panel));
    }

    private void waitForThinking(ChatPanelView panel) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (displayLines(panel).stream().anyMatch(line -> line.contains("*thinking*"))) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for pending worker. Current lines: " + displayLines(panel));
    }

    private String waitForAnyAnswer(ChatPanelView panel) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            String answer = findAnswer(panel);
            if (answer != null) {
                return answer;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for Nemo answer. Current lines: " + displayLines(panel));
    }

    private String findAnswer(ChatPanelView panel) throws Exception {
        for (String line : displayLines(panel)) {
            if (line.contains("nemo> First answer")) {
                return "First answer";
            }
            if (line.contains("nemo> Second answer")) {
                return "Second answer";
            }
        }
        return null;
    }

    private static void submit(ChatPanelView panel, String text) {
        for (char character : text.toCharArray()) {
            dispatch(panel, new KeyStroke(character, false, false));
        }
        dispatch(panel, new KeyStroke(KeyType.Enter));
    }

    private static void dispatch(ChatPanelView panel, KeyStroke keyStroke) {
        var response = panel.processEvent(new org.fisk.swim.event.KeyStrokes(List.of(keyStroke)));
        if (response == org.fisk.swim.event.Response.YES) {
            panel.respond();
        }
    }

    private Path writeFile(String name, String text) throws IOException {
        Path path = tempDir.resolve(name);
        Files.writeString(path, text);
        return path;
    }

    private static String shellIdFromOutput(String output) {
        for (String line : output.split("\\R")) {
            if (line.startsWith("shell_id: ")) {
                return line.substring("shell_id: ".length()).trim();
            }
        }
        throw new AssertionError("No shell_id in output: " + output);
    }

    @SuppressWarnings("unchecked")
    private static List<String> displayLines(ChatPanelView panel) throws Exception {
        var method = ChatPanelView.class.getDeclaredMethod("getDisplayLines");
        method.setAccessible(true);
        return (List<String>) method.invoke(panel);
    }
}
