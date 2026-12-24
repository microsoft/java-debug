# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A Debug Adapter Protocol (DAP) server for Java, built on JDI. It does not run standalone: it ships as an Eclipse/OSGi plugin that Eclipse JDT Language Server (jdt.ls) loads. The main client is the VS Code extension `microsoft/vscode-java-debug`, a separate repo that owns `launch.json` handling and the debug UI.

## Commands

Maven must run on **JDK 21**, even for core-only work: Tycho 5 is loaded as a build extension for every module. On Windows use `mvnw.cmd`.

```sh
./mvnw clean verify        # build everything, run all tests
./mvnw checkstyle:check    # separate CI step, not part of verify

# One core test class (plain JUnit 4); append #methodName for a single method
./mvnw -pl com.microsoft.java.debug.core test -Dtest=LRUCacheTest

# One plugin test class: run from the root, without -pl (#methodName is ignored here)
./mvnw verify -Dtest=JdtSourceLookUpProviderTest -Dsurefire.failIfNoSpecifiedTests=false
```

Plugin tests run inside an Eclipse runtime (Tycho) in the `integration-test` phase, so they need `verify`. `./mvnw test` from the root fails, because the plugin build copies core's packaged jar into its `lib/`.

`JavaDebugServerTest` failed every time it was run alone (seen on Windows, cause unknown) but passes after `JavaDebugEndToEndFunctionalTest`. Run both: `-Dtest=JavaDebugEndToEndFunctionalTest,JavaDebugServerTest`.

The deliverable is `com.microsoft.java.debug.plugin/target/com.microsoft.java.debug.plugin-<version>.jar`, which an LSP client passes to jdt.ls in `initializationOptions.bundles`. `.vscode/launch.json` attaches to a jdt.ls process that has JDWP open on port 1044.

## Architecture

- `com.microsoft.java.debug.core`: protocol, request handlers and JDI session logic. Has no Eclipse dependency; keep it that way.
- `com.microsoft.java.debug.plugin`: jdt.ls integration, plus everything that needs the Java model or the workspace.
- `com.microsoft.java.debug.target` / `.repository`: Tycho target platform and p2 update site.
- `com.microsoft.java.debug.test/project`: debuggee fixtures for core tests, not a Maven module.

**The core/plugin seam is `IProvider`.** Core declares `ISourceLookUpProvider`, `IEvaluationProvider`, `IHotCodeReplaceProvider`, `ICompletionsProvider` and `IVirtualMachineManagerProvider`. The plugin implements them on JDT and registers them in `JdtProviderContextFactory`. Handlers get them through `context.getProvider(...)`.

**Request flow.** The client runs the jdt.ls command `vscode.java.startDebugSession`, handled by `JavaDebugDelegateCommandHandler`. `JavaDebugServer` then opens a one-shot loopback listener and creates a `ProtocolServer` for the connection. `DebugAdapter` maps each `Requests.Command` to the handlers in `adapter/handler`, with separate maps for debug and no-debug launches. Per-session state lives mainly in `DebugAdapterContext`.

**Session handshake.** The README still says the command returns a port number; that is out of date. The caller must pass `protocolVersion >= 2` and gets back `{host, port, authToken, protocolVersion}`, then sends `JavaDebug-Auth: <token>\r\n\r\n` before any DAP traffic. Older clients are rejected unless jdt.ls runs with `-Djava.debug.allowUnauthenticatedLoopback=true`. Every listening socket, including the JDWP listeners used to launch debuggees (`LoopbackSocketListeningConnector`), must bind to loopback only.

**Adding a DAP request** takes a `Command` constant and arguments class in `Requests`, a body in `Responses`, a handler, registration in `DebugAdapter.initialize()`, and a capability flag in `InitializeRequestHandler` if DAP defines one. **Adding a jdt.ls command** takes both `plugin.xml` and the switch in `JavaDebugDelegateCommandHandler`.

### Concurrency and lifetime rules

- **Requests are serialized.** `ProtocolServer.dispatchRequest` joins each handler's future before taking the next request, so a future that never completes hangs the session.
- **`StoppedEvent`s are queued** until the in-flight response has been sent, because VS Code needs that order. Other events go out immediately.
- **JDI events run on one `EventHub` thread**, and all subscribers are called synchronously. The debuggee resumes afterwards unless a subscriber set `debugEvent.shouldResume = false` before returning. Work that decides later (conditional breakpoints, logpoints) must set it to false and then call `eventSet.resume()` itself.
- **Evaluating an expression runs code in the debuggee.** Breakpoint and exception handlers check `IEvaluationProvider.isInEvaluation(thread)` to ignore events it triggers. It also invalidates JDI `StackFrame`s, so keep a `StackFrameReference` and re-read the frame from `StackFrameManager` instead of holding one.
- **Frame and variable ids are only valid while the thread is stopped.** They live in `RecyclableObjectPool`, owned by thread id. Any new resume path must clear the same per-thread state as `ThreadsRequestHandler.resume`.
- **Many handlers have two code paths**, chosen by `context.asyncJDWP()`: sequential JDWP calls, or parallel ones through `AsyncJdwpUtils` for high-latency remotes. Change both.
- **`DebugSettings.getCurrent()` returns a new object after each settings update**, so don't cache it. Fields missing from the update revert to defaults.

### Two JDI implementations

Production uses Eclipse's JDI (`AdvancedVirtualMachineManager` extends `org.eclipse.jdi.internal.VirtualMachineManagerImpl`), while core tests use the JDK's through `Bootstrap`. A passing core JDI test does not prove the behavior in jdt.ls. `JavaDebugEndToEndFunctionalTest` in the plugin covers the real stack.

## Constraints that aren't obvious from the code

- **Language level:** core compiles for Java 11, so no records, switch expressions or text blocks, and newer JDI APIs are called by reflection (see `DebugSession.mayCreateVirtualThreads`). The plugin is Java 21, but is compiled with `--limit-modules java.base,java.logging,java.xml,jdk.jdi,java.compiler`.
- **Plugin dependencies are not resolved from Maven at runtime.** Core and its third-party jars are copied into the plugin's gitignored `lib/` and listed by exact filename. Adding or upgrading one means editing `core/pom.xml`, the `artifactItems` in `plugin/pom.xml`, `Bundle-ClassPath` in `MANIFEST.MF`, and the plugin's `.classpath`. Libraries that come from the target platform (gson, commons-lang3, guava) use `Require-Bundle` instead.
- **The target platform tracks jdt.ls `snapshots/latest`**, so the build can break with no change in this repo.
- **The host's jdt.ls can be older than the target platform**, so calls to recently added JDT or jdt.ls methods are guarded with `catch (NoSuchMethodError)`.
- **A version bump touches 8 files**; `git show 54058b9` is a complete example.
- **Error reporting feeds telemetry.** An exception logged at `SEVERE` is recorded as usage data, message and stack trace included. Raise user mistakes with `AdapterUtils.createUserErrorDebugException`, which is excluded; use `createCompletionException` with an `ErrorCode` for real failures. Recording fails with a `JsonIOException` about `StackTraceElement` unless the JVM runs with `--add-opens java.base/java.lang=ALL-UNNAMED`. jdt.ls's documented launch arguments include that but the plugin tests don't, so these traces show up even in passing builds.

## Checkstyle and test fixtures

- Rules are in `check_style.xml` and apply to main sources only. They require the copyright header and LF line endings. On Windows, `core.autocrlf=true` makes every file fail; CI sets it to `false`.
- Core JDI tests compile and launch the fixtures in `com.microsoft.java.debug.test/project` and break at hard-coded lines (`VariableTest.java:60`, `ShutdownHookTest.java:15` and `:20`). Adding a line above those breaks the tests.
