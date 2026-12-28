# Java Debug Server for Visual Studio Code

## Overview

The Java Debug Server is an implementation of Visual Studio Code (VSCode) Debug Protocol. It can be used in Visual Studio Code to debug Java programs.

## Features
- Launch/Attach
- Breakpoints
- Exceptions
- Pause & Continue
- Step In/Out/Over
- Variables
- Callstacks
- Threads
- Debug console
- Tools for AI agents that debug together with you

## Background

The Java Debug Server is the bridge between VSCode and JVM. The implementation is based on JDI ([Java Debug Interface](https://docs.oracle.com/javase/7/docs/jdk/api/jpda/jdi/)). It works with [Eclipse JDT Language Server](https://github.com/vscjavaci/eclipse.jdt.ls) as an add-on to provide debug functionalities.

## Repository Structure

- com.microsoft.java.debug.core - the core logic of the debug server
- com.microsoft.java.debug.plugin - wraps the debug server into an Eclipse plugin to work with Eclipse JDT Language Server
- com.microsoft.java.debug.mcp - an MCP server that gives AI agents access to debug sessions

## Installation

### Windows:
```
mvnw.cmd clean install
```
### Linux and macOS:
```
./mvnw clean install
```


## Usage with eclipse.jdt.ls

To use `java-debug` as a [jdt.ls](https://github.com/eclipse/eclipse.jdt.ls) plugin, an [LSP client](https://langserver.org/) has to launch [jdt.ls](https://github.com/eclipse/eclipse.jdt.ls) with `initializationOptions` that contain the path to the built `java-debug` jar within a `bundles` array:


```
{
    "initializationOptions": {
        "bundles": [
            "path/to/microsoft/java-debug/com.microsoft.java.debug.plugin/target/com.microsoft.java.debug.plugin-<version>.jar"
        ]
    }
}
```

Editor extensions like [vscode-java](https://github.com/redhat-developer/vscode-java) take care of this.


Once `eclipse.jdt.ls` launched, the client can send a [Command](https://microsoft.github.io/language-server-protocol/specifications/specification-current/#command) to the server to start a debug session:

```
{
  "command": "vscode.java.startDebugSession"
}
```

The response to this request will contain a port number on which the debug adapter is listening, and to which a client implementing the debug-adapter protocol can connect to.


## Debugging together with an AI agent

An AI agent such as [Claude Code](https://code.claude.com/docs) can take part in your debug session. You press F5 in VS Code, and the agent works on the same running program: it sees where threads are stopped, reads variables and output, evaluates expressions, sets breakpoints, steps and continues. It can also launch a program or attach to one by itself.

There are two parts. The debugger inside the Java language server opens an endpoint for agents, which is off by default. The MCP server in `com.microsoft.java.debug.mcp` is a small program that the agent starts. It offers the tools and passes the calls on to the endpoint.

### Setup

1. Build this repository with `./mvnw clean verify` (on Windows `.\mvnw.cmd clean verify`). Maven has to run on JDK 21, so `JAVA_HOME` must point to one. You need these two files:
   - `com.microsoft.java.debug.plugin/target/com.microsoft.java.debug.plugin-<version>.jar`
   - `com.microsoft.java.debug.mcp/target/com.microsoft.java.debug.mcp-<version>.jar`
2. Close VS Code. Replace the jar in the `server` folder of the extension [Debugger for Java](https://marketplace.visualstudio.com/items?itemName=vscjava.vscode-java-debug) with the first one. Keep the file name that is there, because the extension looks for it.

   The Java language server keeps parts of the old jar for as long as the version number is the same. If it is, start VS Code and run the command *Java: Clean Java Language Server Workspace* once.
3. Add `-Djava.debug.mcp.enabled=true` to the setting `java.jdt.ls.vmargs` and reload the window. Your value replaces the default one, so keep what is there. With the default of the extension *Language Support for Java* it looks like this:

   ```json
   "java.jdt.ls.vmargs": "-XX:+UseParallelGC -XX:GCTimeRatio=4 -XX:AdaptiveSizePolicyWeight=90 -Dsun.zip.disableMemoryMapping=true -Xmx2G -Xms100m -Xlog:disable -Djava.debug.mcp.enabled=true"
   ```

   If a workspace has its own value for this setting, add it there as well.
4. Copy the second file to a folder outside of this repository. On Windows, a running server locks its jar, and the next build with `clean` would fail. Then tell the agent about the server. It needs Java 11 or later. For Claude Code:

   ```
   claude mcp add --scope user java-debug -- java -jar /path/to/com.microsoft.java.debug.mcp-<version>.jar
   ```

   Use the full path of `java` if the one on your `PATH` is older. Any other MCP client that talks to a server through its standard streams works as well.

Then open a Java file with a `main` method or press F5, because the debugger only starts at that moment. Start the agent in the folder of your project and ask it something like *"The program is stopped at my breakpoint. Why is the total negative?"* If several VS Code windows are open, the agent finds the one that has this folder.

### Tools

| | |
|---|---|
| Sessions | `list_sessions`, `launch`, `attach`, `end_session` |
| State | `get_state`, `wait_for_stop`, `get_output`, `get_exception_info` |
| Threads and variables | `list_threads`, `get_stack`, `get_variables`, `evaluate`, `set_variable` |
| Breakpoints | `set_breakpoint`, `remove_breakpoint`, `list_breakpoints`, `set_exception_breakpoints` |
| Execution | `continue`, `step`, `pause` |
| Several agents | `claim_thread`, `release_thread` |

Claude Code asks before it uses a tool. To allow all of them, add `mcp__java-debug__*` to `permissions.allow` in its settings. Remember that `evaluate` can run any code in your program.

### What to expect

- **You see what the agent does.** Its breakpoints appear in the editor, and the text of each one tells who set it and under which condition it stops. When it steps or continues, VS Code follows. The debug console says when an agent joins or leaves.
- **You stay in charge.** The agent can't remove your breakpoints or end your session. If you remove or disable one of its breakpoints, it is gone and the agent is told so. If you set one of your own on the same line, yours counts.
- **Nothing stands still because of an agent that is gone.** When it ends or is killed, its breakpoints are removed. Threads that it had claimed or that only stopped because of it continue, while threads at your own breakpoints stay stopped. A program that it launched is terminated, and one that it attached to runs on.
- **Several agents can work at the same time.** A breakpoint stops only the thread that gets there, so each agent can take a thread of its own and reserve it with `claim_thread`. This does not work if your setting is to suspend all threads.
- **Sessions that an agent starts are not shown in VS Code.**

### Security

The endpoint accepts connections from your own computer only. They need a random token that changes whenever the language server starts. It is in a file in `~/.java-debug-mcp` that only you can read. Whoever has it can run code in the programs that you debug, so leave the endpoint off if you don't use it.

### Known limits

- A stop can bring the window of VS Code to the front, also if the agent caused it. The setting `"debug.focusWindowOnBreak": false` prevents that.
- If a program was started with *Run Without Debugging*, the agent can only read its output.
- When an agent chooses to stop at exceptions, the checkboxes in VS Code don't show it.
- When an agent sets a breakpoint, VS Code ends *Deactivate Breakpoints*.
- An expression that never finishes blocks its thread until it does. The rest of the program can still be debugged.
- While a file has unsaved changes, or was changed on disk and VS Code hasn't loaded it yet, a breakpoint of an agent next to one of yours can be mistaken for it. The debugger then treats both as yours, so one of the agent's can be left over. The same can happen if VS Code crashes. Remove it like any other.

License
-------
EPL 1.0, See [LICENSE](LICENSE.txt) file.
