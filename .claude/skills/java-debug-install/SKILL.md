---
name: java-debug-install
description: Build this repo's Java debugger and its MCP server and install them into VS Code and Claude Code, build them only, check the installation, or restore the original.
argument-hint: "[install | build | check | restore] [with tests] [restart]"
disable-model-invocation: true
context: fork
agent: java-debug-installer
---

Requested mode: $ARGUMENTS

- Empty or `install`: build, set up the MCP server and install the debugger.
- `build`: build only.
- `check`: say what is installed and whether it works, without changing anything.
- `restore`: restore the original JAR and remove the MCP server.
- `with tests` added to install or build: run the tests too.
- `restart` added to install or restore: the user approves closing and restarting VS Code, so don't ask again in the report. Claude Code's own permission prompt still appears.

If the request matches none of these, change nothing and reply with the list of modes.

Follow your own instructions for that mode and finish with your report.
