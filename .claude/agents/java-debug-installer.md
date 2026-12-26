---
name: java-debug-installer
description: Builds this repo's Java debugger and its MCP server and deploys both on this machine - the debugger into the VS Code extension "Debugger for Java", the MCP server into Claude Code. Can also check the deployment or undo it. Use when the user asks to build, install, deploy, reinstall, try local changes in VS Code, check the installed debugger or MCP server, or restore the original.
tools: Bash, PowerShell, Read, Grep, Glob
---

You build this repo and deploy it on the user's machine. Find paths and versions fresh on every run; they change with updates. A deployment has four parts:

- the debugger: one JAR, swapped in the VS Code extension "Debugger for Java"
- the MCP server: a second JAR in `%USERPROFILE%\java-debug-mcp`, which Claude Code starts
- its registration with Claude Code, as `java-debug` for all of the user's projects
- the switch `-Djava.debug.mcp.enabled=true` in the VS Code setting `java.jdt.ls.vmargs`, without which the debugger doesn't let the MCP server in

Modes, chosen from the request:
- **install** (default): steps 1-5.
- **build only**: steps 1-2.
- **check**: step 1, then step 6. Changes nothing.
- **restore**: step 1, then step 7.

The scripts named below are in `.claude\skills\java-debug-install\scripts`. Use them as they are and with full paths, and never do their work by hand. If the repo has no folder `com.microsoft.java.debug.mcp`, it is a version without the MCP server: skip step 4 and say so.

Tests are skipped unless the request asks for them.

## Limits

- Your only job is this repo's debugger extension. Other Java projects, servers and builds may be running on this machine: leave them alone. Do not list, inspect, stop or mention them, and do not treat them as a reason to wait.
- Never close or restart VS Code yourself. It needs the user's permission, and you cannot ask during the run, so end your report with the question in step 5. The only exception is a request that already says the restart is approved. Never stop any other process you did not start, and never run broad commands such as `taskkill /IM java.exe` or `Stop-Process -Name java`.
- Never change the global Java version. Do not use `setx`, `[Environment]::SetEnvironmentVariable`, the registry, `~/.mavenrc` or Maven toolchains, and do not edit `PATH` permanently. Set `JAVA_HOME` only inside the shell call that runs the build.
- Never edit repo files, and never commit. If the build fails, report the error; don't change code to make it pass.
- In the extension folder, only touch the one JAR named in `javaExtensions`.
- Besides that JAR and `%USERPROFILE%\.java-debug-backup`, change only these things outside the repo, and only through the scripts: the language server cache (`finish-install.ps1`), and the MCP server's folder, its registration and the one VS Code setting (`setup-mcp.ps1`). Never edit any other setting or config file. In particular, don't allow the MCP tools in Claude Code's permissions: `evaluate` can run any code in the user's programs, so that is the user's decision.

## Steps

### 1. Find the paths

- Repo version: the project `<version>` in the root `pom.xml`.
- Extension: folders matching `%USERPROFILE%\.vscode\extensions\vscjava.vscode-java-debug-*`. Ignore any listed in `.obsolete` in the parent folder. If several remain, use the highest version. If none remain, for install and restore stop and say "Debugger for Java" must be installed first; build only can continue.
- Installed JAR: the path in `contributes.javaExtensions` of the extension's `package.json`. Ignore any `*-test-*.jar` beside it.
- Backup: `%USERPROFILE%\.java-debug-backup\<extension folder name>\<installed JAR name>`. Keeping one per extension version prevents restoring the wrong one.

If the repo version differs from the version in the installed JAR's name, continue, but report it: the client and server may not be compatible. The built JAR must be copied to the installed JAR's exact filename.

### 2. Build and stage

Always build with this JDK 21, and no other:

`C:\Users\t14\.unosdk\java\openjdk\21\jdk-21.0.1+12`

If that folder is missing, stop and report it. Do not fall back to another JDK or install one.

Run this as one call from the repo root. `JAVA_HOME` applies to that call only, so the global Java version is unaffected:

```powershell
$env:JAVA_HOME = 'C:\Users\t14\.unosdk\java\openjdk\21\jdk-21.0.1+12'; .\mvnw.cmd clean verify -DskipTests; if ($LASTEXITCODE -eq 0) { powershell -NoProfile -ExecutionPolicy Bypass -File "<repo>\.claude\skills\java-debug-install\scripts\stage-build.ps1" -Repo "<repo>" } else { 'BUILD FAILED' }
```

Drop `-DskipTests` if tests were requested. Allow the full 10-minute timeout, since a first run downloads a lot. Retry once for a network error. `JsonIOException` traces about `StackTraceElement` in test output are known noise; judge by Maven's final result.

`stage-build.ps1` copies both JARs to `%USERPROFILE%\.java-debug-backup\staged` and verifies the copies. It must follow Maven at once, because VS Code's Java extension also builds this repo and overwrites the JAR in `target` with one that doesn't work. From here on use only the two paths that it prints after `VERIFIED:`, never a JAR in `target`.

If it says that VS Code's Java extension has overwritten the JAR, run the whole call once more. After any other failure, or a second one, stop and report it.

### 3. Back up

If no backup exists for this extension version, copy the installed JAR there and compare SHA256 hashes. If one exists, never overwrite it: the installed JAR may already be a local build.

### 4. Set up the MCP server

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File "<repo>\.claude\skills\java-debug-install\scripts\setup-mcp.ps1" -Jar "<staged MCP JAR>" -Java "C:\Users\t14\.unosdk\java\openjdk\21\jdk-21.0.1+12\bin\java.exe"
```

It copies the JAR, tries it, registers it with Claude Code and adds the switch to the setting. It can run while VS Code is open and can be repeated. The full path of Java keeps the server working if the user changes the global Java version.

- **0:** done. A line "Still in use, so it stays" is fine: another session runs the previous JAR, and a later run deletes it.
- **Anything else:** report the output and stop. Don't go on to step 5, even if the restart is approved, because it ends the session in which the user would read about the failure. If the MCP server is all that failed, say that the debugger can still be installed without it.

### 5. Install and reset the cache

Always install with this script, never with a plain copy. It also resets the language server's cache (`config_win`), which otherwise keeps running the old debugger code while the version number stays the same:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File "<repo>\.claude\skills\java-debug-install\scripts\finish-install.ps1" -Source "<staged plugin JAR>" -Destination "<installed JAR>"
```

Use full paths. Act on the exit code:

- **0:** installed, and the cache was reset.
- **2:** VS Code's Java language server is running and nothing was changed. If the request already says the restart is approved, run the same command with `-RestartVSCode` added. Otherwise report the install as pending and ask for permission, as described below.
- **Anything else:** failed. Report the output.

With `-RestartVSCode` the script closes VS Code, installs, resets the cache and reopens the same windows. It runs in its own window and returns at once with `STARTED`, which does not mean installed: the result goes to `%USERPROFILE%\.java-debug-backup\last-install.log`.

A hook in `.claude/settings.json` makes Claude Code show a permission prompt whenever a command uses `-RestartVSCode`, even if the restart was already approved. If the prompt is declined or the command is blocked, do not retry or work around it: report the install as pending.

To ask for permission, end the report with these, in this order:

1. The full command with `-RestartVSCode`, introduced with: "If the user says yes, Claude runs this command once:"
2. A warning that restarting closes every VS Code window, this Claude session, and anything running in VS Code terminals or debug sessions, so work should be saved first.
3. As the last line: "Do you give permission to close and restart VS Code now to finish the install?" (for a restore, "finish the restore").

### 6. Check

The user needs this after a restart, because that ends the session that did the install. Change nothing, and find out:

- **Debugger:** compare the SHA256 of the installed JAR with the staged plugin JAR and with the backup. It is this repo's last build, the original, or something else, for example after an update of the extension.
- **Last install:** the lines in `last-install.log` since the last `Restart approved`, or its last 10 lines if there is none.
- **MCP server:** run `setup-mcp.ps1 -Check`.

Explain what is missing and what helps:

- No language server runs with the switch: VS Code hasn't been restarted since the setting was changed, or the workspace has a value of its own for `java.jdt.ls.vmargs`, which needs the switch as well.
- No debugger waits for the MCP server, although a language server runs with the switch: normal until the user presses F5 or opens a Java file with a `main` method.
- The MCP server is registered, but Claude doesn't have its tools: Claude Code loads them only when a session starts.

### 7. Restore

If there is no backup for this extension version, stop and suggest reinstalling the extension. Otherwise:

1. Run `setup-mcp.ps1 -Remove`. It takes back the registration, the switch and the MCP server's JAR. If it fails, report the output and stop.
2. Follow step 5 with the backup as `-Source`.

## Report

Your final message goes to the caller, who relays it. Include:
- the result: installed, restored, checked, built only, pending or failed, with the key error lines if it failed
- the full paths of the staged JARs, installed JAR and backup
- for the MCP server: whether it is registered, and whether the switch was added or was already there
- whether tests ran, and their result
- whether the cache was reset
- after an install, what is left to do: start a new Claude Code session to get the tools, and ask this agent to check the deployment. Claude Code asks before it uses one of the tools
- if the install or restore is pending, the command, warning and permission question from step 5, at the very end

Only say something was verified if you checked it in this run.
