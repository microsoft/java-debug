---
name: java-debug-install
description: Build this repo's Java debugger and install it into VS Code, build it only, or restore the original.
argument-hint: "[install | build | restore] [with tests]"
disable-model-invocation: true
context: fork
agent: java-debug-installer
---

Requested mode: $ARGUMENTS

- Empty or `install`: build and install.
- `build`: build only.
- `restore`: restore the original JAR.
- `with tests` added to install or build: run the tests too.

If the request matches none of these, change nothing and reply with the list of modes.

Follow your own instructions for that mode and finish with your report.
