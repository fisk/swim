# SWIM

SWIM stands for *Seriously Vamped Vi IMproved*. It is a Java terminal editor with Vim-style modal editing, split panes, workspace-level apps, reloadable plugins, language tooling, and the built-in Nemo assistant.

This README is a project map. Day-to-day editor usage, beginner tutorials, and plugin workflows live in the in-editor help system so they stay close to the implementation and keybinding discovery.

## Quick Start

```bash
# 1. Install JDK 25+.
# 2. Clone SWIM into ~/.swim.
git clone <your-fork-or-this-repo-url> ~/.swim
cd ~/.swim

# 3. Use the JDK at ~/.swim/jdk (with ZGC adaptive heap sizing support).
export JAVA_HOME="$HOME/.swim/jdk"
export PATH="$JAVA_HOME/bin:$PATH"

# Build the editor, all plugins, and runtime image.
mvn package

# 4. Put the public launcher on PATH.
export PATH="$HOME/.swim/bin:$PATH"

# 5. Launch SWIM.
swim

# Open one file, several files, or a directory.
swim README.md
swim README.md pom.xml
swim .
```

The installed man page is generated from the in-editor `:help` document and paired with that `bin` directory at `~/.swim/share/man/man1/swim.1`.
On macOS and most Linux systems, adding `~/.swim/bin` to `PATH` also lets `man swim` find it.
If `manpath` does not list `~/.swim/share/man`, add:

```bash
export MANPATH="$HOME/.swim/share/man:${MANPATH:-}"
```

Startup behavior:

- `swim` opens an editable `*scratch*` buffer.
- `swim <file> [file...]` opens the requested file set, creating missing files when possible.
- `swim <directory>` opens the built-in directory browser for that directory.
- Normal launches do not restore an old session. `:reload` and `:rebuild` preserve the current editor state while the runtime restarts.
- Normal launches attach to a background SWIM session server. Use `swim --attach <name>` to attach the terminal client directly to a named session, `:sessions` to list live editor instances, and `:session <name>` to move the current terminal client to another named instance. New session app processes start from the client current working directory when it still exists. If a managed session is wedged, `swim --kill-session <name>` asks the server to terminate that session process tree.

`mvn package` installs runtime artifacts into:

- `~/.swim/bin`
- `~/.swim/image`
- `~/.swim/plugins`
- `~/.swim/private-plugins` (optional, locally managed plugins)
- `~/.swim/share/man`
- `~/.swim/deps/oracle.oracle-java`

The launcher in `bin/swim` is a single-source Java entry point. Its shebang points at the image's embedded `bin/java`, not whatever `java` happens to be on `PATH`. Runtime code is loaded from `plugins/`, so SWIM can rebuild and reload itself without running directly from `target/`.

## Getting Help

Run `:help` inside SWIM to open the dedicated help workspace. It has a chapter tree on the left and the current chapter on the right, with beginner material, command reference, editor workflows, integrations, configuration notes, and plugin-provided chapters.

The top context bar and `:` command popup discover available key bindings from the active view and configured remaps. Use them for quick local hints, and use `:help` for the fuller tutorial.

Unexpected errors open a report in a split to the right of your source. Reports include the exception chain, operation, thread, editor location, runtime details, and log path. Focus the report and press `y` to copy it to the system clipboard, `[` / `]` to browse recent errors, or `q` to close it; `:errors` reopens the session's reports. Repeated failures share one report. Error details remain private to the host and are unavailable to Nemo's editor-control tools.

Reports are also saved as plain text under `~/.swim/error-reports/`. Read `~/.swim/error-reports/latest.txt` for the latest saved error; up to 50 timestamped reports are retained across restarts. The report pane includes its saved path and shows any save failure. Set the JVM property `swim.error.dir` to choose another directory.

Nemo can read the same documentation through the `swim_help` tool or the Nemo chat command `:swim-help [topic]`.

## Feature Areas

The core editor includes modal editing, normal/insert/visual modes, visual block mode, Vim-style operators and text objects, registers, macros, marks, jumps, folds, search, substitutions, splits, project-scoped buffer groups, stable bottom tabs with rename/reorder support, quickfix/location lists, directory browsing, shell workspaces, mouse selection, project search, and a tmux-style `Ctrl-b` prefix for tab and frame management.

Language tooling is plugin-backed. Java uses the bundled Oracle/NetBeans language-server payload inside the editor JVM, sharing its Java heap. Reload shuts down that runtime's platform services and threads, removes its JVM-wide registrations, and releases its class loaders while preserving workspace caches. C and C++ use `clangd` and recognize common source/header extensions including `.c`, `.cc`, `.cpp`, `.cxx`, `.h`, `.hh`, `.hpp`, and `.hxx`. Diagnostics, line highlighting, completion, hovers, code actions, and project diagnostic navigation share the same editor UI.

Workspace apps include Help, Todo, Shell, Git, Mail, Slack, and debugger panels. Todo stores items in an H2 database. Mail and Slack keep their account/workspace data under the SWIM home directory. The Git plugin provides local status/history tools plus GitHub pull-request browsing, saved PR views, fetch, review modes, changed-file navigation, hunk coloring, and plugin help chapters.

Nemo is the built-in assistant and harness. It uses the langchain4j chat backend for OpenAI-compatible models and other supported providers, and adds web search, MCP servers, delegated workers, plugin tools, bounded context management, host-visible approvals, and OS command sandboxing where available. Nemo can either work through file/project tools or, with explicit host approval, directly control the editor through sandbox-aware key streams and host-filtered screen snapshots. Nemo-visible editor control is intentionally restricted: private integrations such as Mail and host-only notifications are not exposed to Nemo.

In Nemo, `:model` opens a model picker followed by a reasoning-level picker. Type to filter, use the arrow keys and Enter to choose, or Escape to cancel without changing either setting. Both settings are saved together for the conversation and apply to its next request. `:reasoning` and `:reasoning-effort` are compatibility aliases for the same picker.

For `provider=chatgpt`, Nemo discovers models and their supported reasoning levels through the signed-in `codex app-server` account (`codex` must be on PATH). It asks for a fresh catalog whenever the picker opens; it does not start a Codex conversation or send an inference request. This uses the Codex account, so it should be the same account used by Nemo's ChatGPT credentials. API-key OpenAI/Responses connections query their configured `/models` endpoint, which does not advertise reasoning capabilities; those models offer **Provider default**, omitting the reasoning override. If discovery fails, the menu explicitly falls back to configured model names without guessing OpenAI reasoning capabilities. Other providers continue to use `model_options` and `reasoning_effort_options` from `nemo.conf`.

### Multiple Nemo accounts

`:account` opens an account picker, then that account's model and reasoning
pickers. `:account research` skips directly to the named account's models.
The existing conversation and history stay intact; subsequent requests send
that history to the chosen backend. Escape cancels the entire selection.
Finish or abort any active request before changing accounts. `:model` continues
to use the currently selected account.

All accounts live in `~/.swim/nemo/nemo.conf`. The first account declared is the
default for new conversations; ordering is not alphabetical. Use names made of
letters, digits, underscores and hyphens:

```properties
# ~/.swim/nemo/nemo.conf
account.personal.provider=chatgpt
account.personal.base_url=https://chatgpt.com/backend-api/codex
# Keep your existing ChatGPT credential command under account.personal.api_key_command.

account.research.provider=responses
account.research.base_url=https://api.openai.com/v1
account.research.api_key=YOUR_API_KEY

# Shared settings stay outside account prefixes.
tool.permission_mode=workspace-write
```

Enter API keys directly in the account's `api_key` setting locally. Environment
variables and separate account files are not required. Keep `nemo.conf` private
(for example, `chmod 600 ~/.swim/nemo/nemo.conf`) and out of version control;
never paste it or its keys into a conversation. Existing ChatGPT OAuth credential
commands can remain under that account's `api_key_command` setting.
Each profile independently supplies credentials, headers, organization/project,
endpoint, model options and generation settings; credentials and connection
headers are never inherited from the previous account. Tool permissions, MCP
configuration, workspace and system prompt remain those of the conversation.
JSON configuration uses an ordered `"accounts"` object mapping names to ordinary
connection-settings objects. Existing flat single-account configs remain readable
as a legacy `default` account. Old saved `default` selections migrate to the first
named account; after selection, the actual name is saved, so reordering the file
does not change an existing conversation's account. Separate account files are
no longer read.

The selected account name, model and reasoning level are saved with the session,
not its credentials. Missing saved profiles block requests instead of silently
falling back to another account. Account menus and changes are host-only.
The API-key catalog reflects the configured endpoint's model list, not a guarantee
that every listed model supports Nemo's text/tool workflow. No special model IDs
or account entitlements are assumed.

## Architecture

SWIM is split into a small launch boundary, a session server, and versioned editor runtimes. The launcher should stay deliberately thin: it resolves the build/image location, starts or connects to the session server, builds an app launch command for the version being invoked, sends explicit attach/kill requests, and relays raw terminal I/O. The session server owns live sessions, terminal attachment, detachment, switching, and process-tree termination. App processes are launched directly with stdio pipes; SWIM does not depend on an external `script`/PTY wrapper between the server and editor runtime.

Each live editor session is a separate app process. When a client attaches, it sends the server the client current working directory, the user launch arguments, and the exact app command that should start that session. That is the version boundary: after `:rebuild`, new sessions can start with the rebuilt runtime while existing sessions keep running the older command they were created with. The server must not derive app launch commands from its own code version.

Detaching a client, such as with `:detach` or the tmux-style `Ctrl-b d` binding, leaves the server-side session running. `:q` follows Vim window semantics: it closes the current frame first, then the current tab, and only exits the app process when the last tab is gone. The tmux-style `Ctrl-b &` binding closes the current tab directly. App process exit removes the session from the server.

Use `:exit` to shut down the editor without closing each workspace or split first. It refuses to exit if any open buffer has unsaved edits; save them first, or use `:exit!` to explicitly discard them. Neither command saves buffer contents automatically.

The session server is intentionally a separate `swim-session` module. It exposes the live-session API used by the editor and Nemo, implements the Unix-domain socket protocol, and detaches itself from the terminal.

The client, session server, and editor app JVMs use `-XX:+UseZGC -XX:+ZAdaptiveHeapSizing`. SWIM no longer sets fixed `-Xmx128M` or `-Xmx4G` limits or a `SoftMaxHeapSize=1G` target; the collector adjusts heap capacity adaptively. Use the JDK installed at `~/.swim/jdk`, which must support `ZAdaptiveHeapSizing`, for both Maven builds and the generated runtime image. A generic JDK 25+ is not sufficient to guarantee this feature: launch options include `-XX:+IgnoreUnrecognizedVMOptions`, so an unsupported adaptive-sizing flag can otherwise be silently ignored. The installed launcher runs `~/.swim/image/bin/java`, built from that JDK.

Editor app JVMs also enable string deduplication and `--sun-misc-unsafe-memory-access=allow`, and, on Java 26+, `--enable-final-field-mutation=ALL-UNNAMED --illegal-final-field-mutation=allow`. Use `:gclog` to inspect the GC log or `:gclogpath` to display its absolute path. The GC initialization entry `Heap Sizing: Adaptive (Implicit Boundaries)` confirms adaptive sizing is active.

## Runtime Layout

This repository currently builds these Maven modules:

- `swim-launcher`: the stable host API, thin client launch path, plugin loading, rebuild/reload boundary, and `jlink` image installer.
- `swim-session`: the background session server, Unix-domain socket protocol, and public live-session API.
- `swim-core`: the editor core, UI, modes, commands, help system, shell, Todo, Nemo, LSP/debug integration points, and shared runtime services.
- `swim-java-lsp`: Java language-support plugin.
- `swim-clangd-lsp`: C/C++ language-support plugin.
- `swim-java-debug`: Java debugger provider plugin.
- `swim-cpp-debug`: C/C++ debugger provider plugin.
- `swim-tree-view`: project tree plugin.
- `swim-email`: mail workspace plugin.
- `swim-git`: Git and GitHub review workspace plugin.
- `swim-slack`: Slack workspace plugin.

Installed plugin jars and their shared runtime dependencies live under `plugins/`. Plugins can preload lightweight metadata such as help chapters and key bindings before their full UI/runtime code is loaded.

Private or company-only plugins belong in `~/.swim/private-plugins`, not in this source tree. Put the plugin jar and any module dependencies directly in that directory; SWIM discovers them alongside its managed plugins, and `:reload`/`:rebuild` leave the directory untouched. Set `SWIM_PRIVATE_PLUGIN_PATH` (or the JVM property `swim.private-plugin-path`) to a path-separated list of additional plugin directories when company tooling is installed elsewhere. Private plugin modules take precedence over matching managed plugin module names, but may not replace `org.fisk.swim.core`. Private plugins use the same `SwimPlugin` service-provider API and Nemo permission controls as public plugins. Only place code you trust in these directories; SWIM never discovers plugins from the current project automatically.

The main plugin API lives under `swim-launcher/src/main/java/org/fisk/swim/api/`. Existing plugin modules are the best references for new plugins because they show the current preload, keybinding, panel, command, help, and Nemo-tool integration patterns.

## Configuration And State

SWIM reads user configuration from `~/.swim/config.json`. That file is for editor options, normal-mode remaps, startup commands, and color themes.

Theme colors live under `theme.colors`. Keys are lower-case role names such as `mode.normal`, `text.primary`, `surface.background`, `command.foreground`, `diagnostic.error.background`, `semantic.keyword`, `completion.kind.function`, `mail.unread.foreground`, and `git.commit.hash`. Values can be literal colors such as `#ff00ff` or another role name such as `accent.gold`. Plugins may also use custom role names; define the same role in `theme.colors` to theme that plugin without changing core.

Runtime state is kept under the SWIM home directory:

- `~/.swim/session.json`: reload/rebuild session snapshot.
- `~/.swim/nemo/`: Nemo configuration, sessions, approvals, and related assistant state.
- `~/.swim/email/`: mail account configuration and local mail database.
- `~/.swim/slack/`: Slack workspace configuration and cache.
- `~/.swim/todo/`: Todo H2 database.

Project-local `.swim` files or directories are used for repository/project settings such as C/C++ compilation database location and Git pull-request saved views. The relevant help chapters document the exact keys.

## Development

Useful commands while working on SWIM:

```bash
mvn test
mvn package
PATH="$HOME/.swim/bin:$PATH" swim .
```

Inside a running editor:

- `:reload` reloads already-built runtime plugins.
- `:rebuild` rebuilds the project and then reloads.
- `:upgrade` is an alias for `:rebuild`.

The terminal reload regression uses `InstalledSwimDriver` and `TmuxSession`:

```bash
mvn -pl swim-core -am -Dtest=NoSuchTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dit.test=ReloadSessionIT,TmuxSessionIT -Dfailsafe.failIfNoSpecifiedTests=false verify
```

Each harness session uses its own tmux server socket and test configuration, and cleanup targets only that session. Tests retain exited panes until cleanup so failures include terminal output. Set `-Dswim.test.tmux=/path/to/tmux` to test with a different binary; the system `next-3.4` build on some hosts aborts during `capture-pane`.

When changing Nemo editor-control behavior, read `AGENTS.md` first. It documents the sandboxing boundary and the expectation that commands, key actions, workspace actions, and plugin actions explicitly decide whether they are allowed during Nemo-driven editor control.

## License

SWIM is licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE). Third-party dependencies remain under their own licenses.
