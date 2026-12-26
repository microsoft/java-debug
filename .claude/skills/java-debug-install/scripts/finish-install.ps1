# Puts a debugger JAR into the VS Code extension and resets the Java language server's cache.
#
# The cache matters because the server extracts the debugger core once and keeps using that
# copy for as long as the plugin version stays the same.
#
# Without -RestartVSCode: installs only if the language server is not running (exit code 2 if it is).
# With -RestartVSCode: closes VS Code, installs, and reopens the same windows. Get the user's
# permission first. The work runs in a new window, because closing VS Code also ends Claude.
param(
    [Parameter(Mandatory = $true)][string]$Source,
    [Parameter(Mandatory = $true)][string]$Destination,
    [switch]$RestartVSCode,
    [switch]$Detached,
    [string]$CacheRoot = "$env:APPDATA\Code\User\globalStorage\redhat.java",
    [string]$LogFile = "$env:USERPROFILE\.java-debug-backup\last-install.log",
    [int]$CloseTimeoutSeconds = 120
)

$ErrorActionPreference = 'Stop'

function Write-Log([string]$Message) {
    $line = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $Message"
    Write-Host $line
    Add-Content -LiteralPath $LogFile -Value $line -Encoding UTF8
}

function Get-JavaServer {
    Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" |
        Where-Object { $_.CommandLine -match '\\extensions\\redhat\.java-' }
}

function Get-VSCode {
    Get-Process -Name Code -ErrorAction SilentlyContinue
}

# Command line arguments that reopen the windows VS Code has open now.
function Get-ReopenArguments([string]$StateFile) {
    $result = @()
    if (Test-Path -LiteralPath $StateFile) {
        $state = (Get-Content -LiteralPath $StateFile -Raw -Encoding UTF8 | ConvertFrom-Json).windowsState
        foreach ($window in @($state.openedWindows) + @($state.lastActiveWindow)) {
            if (-not $window) { continue }
            if ($window.folder) {
                $argument = "--folder-uri `"$($window.folder)`""
            } elseif ($window.workspaceIdentifier.configURIPath) {
                $argument = "--file-uri `"$($window.workspaceIdentifier.configURIPath)`""
            } else {
                continue
            }
            if ($result -notcontains $argument) { $result += $argument }
        }
    }
    return $result
}

# Asks every VS Code window to close, as if the user clicked X. Never kills anything.
function Close-VSCodeWindows {
    Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
public static class JavaDebugWindows {
    delegate bool EnumProc(IntPtr window, IntPtr data);
    [DllImport("user32.dll")] static extern bool EnumWindows(EnumProc callback, IntPtr data);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll")] static extern int GetWindowTextLength(IntPtr window);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr window, out uint pid);
    [DllImport("user32.dll")] static extern bool PostMessage(IntPtr window, uint message, IntPtr w, IntPtr l);
    public static List<IntPtr> Find(int[] pids) {
        var found = new List<IntPtr>();
        EnumWindows((window, data) => {
            uint pid;
            GetWindowThreadProcessId(window, out pid);
            if (IsWindowVisible(window) && GetWindowTextLength(window) > 0 && Array.IndexOf(pids, (int)pid) >= 0) {
                found.Add(window);
            }
            return true;
        }, IntPtr.Zero);
        return found;
    }
    public static void Close(IntPtr window) { PostMessage(window, 0x0010, IntPtr.Zero, IntPtr.Zero); }
}
'@
    foreach ($window in [JavaDebugWindows]::Find([int[]]@(Get-VSCode | ForEach-Object { $_.Id }))) {
        [JavaDebugWindows]::Close($window)
    }
}

# Renames each language server cache, keeping one old copy. The Java extension recreates it.
function Reset-JavaCache([string]$Root) {
    $caches = @(Get-ChildItem -Path (Join-Path $Root '*\config_win') -Directory -ErrorAction SilentlyContinue)
    foreach ($cache in $caches) {
        $old = Join-Path $cache.Parent.FullName 'config_win.old'
        if (Test-Path -LiteralPath $old) { Remove-Item -LiteralPath $old -Recurse -Force }
        Rename-Item -LiteralPath $cache.FullName -NewName 'config_win.old'
        Write-Log "Cache reset: $($cache.FullName)"
    }
    if ($caches.Count -eq 0) { Write-Log "No cache to reset under $Root" }
}

# Cache first: if it is locked this fails before the JAR is touched.
function Install-Jar {
    Reset-JavaCache $CacheRoot
    Copy-Item -LiteralPath $Source -Destination $Destination -Force
    if ((Get-FileHash -LiteralPath $Source).Hash -ne (Get-FileHash -LiteralPath $Destination).Hash) {
        throw 'The installed JAR does not match the source JAR.'
    }
    Write-Log "INSTALLED OK: $Destination"
}

New-Item -ItemType Directory -Force -Path (Split-Path $LogFile) | Out-Null
foreach ($path in $Source, $Destination) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        Write-Log "FAILED, nothing changed: file not found: $path"
        exit 1
    }
}

if (-not $RestartVSCode) {
    if (Get-JavaServer) {
        Write-Log 'PENDING, nothing changed: the VS Code Java language server is running.'
        exit 2
    }
    try { Install-Jar; exit 0 } catch { Write-Log "FAILED: $_"; exit 1 }
}

if (-not $Detached) {
    # Started through WMI so it is not a child of VS Code and survives it closing.
    $command = "powershell.exe -NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`" -Source `"$Source`" " +
        "-Destination `"$Destination`" -CacheRoot `"$CacheRoot`" -LogFile `"$LogFile`" " +
        "-CloseTimeoutSeconds $CloseTimeoutSeconds -RestartVSCode -Detached"
    $started = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = $command }
    if ($started.ReturnValue -ne 0) {
        Write-Log "FAILED, nothing changed: could not start the installer (code $($started.ReturnValue))."
        exit 1
    }
    Write-Host "STARTED: VS Code closes in about 15 seconds. Result will be in $LogFile"
    exit 0
}

$code = $null
$reopen = @()
$exitCode = 1
try {
    Write-Log 'Restart approved. Closing VS Code in 15 seconds...'
    Start-Sleep -Seconds 15
    $code = Get-VSCode | Where-Object Path | Select-Object -First 1 -ExpandProperty Path
    $reopen = @(Get-ReopenArguments "$env:APPDATA\Code\User\globalStorage\storage.json")
    Close-VSCodeWindows
    Write-Log 'Waiting for VS Code to close. If it asks about unsaved files, please answer it.'
    $deadline = (Get-Date).AddSeconds($CloseTimeoutSeconds)
    while ((Get-VSCode) -or (Get-JavaServer)) {
        if ((Get-Date) -gt $deadline) {
            throw 'VS Code or its Java language server is still running, so nothing was changed.'
        }
        Start-Sleep -Seconds 1
    }
    Install-Jar
    $exitCode = 0
} catch {
    Write-Log "FAILED: $_"
} finally {
    if ($code) {
        # Windows that never closed are only focused by this, not opened twice.
        Remove-Item Env:ELECTRON_RUN_AS_NODE -ErrorAction SilentlyContinue
        if ($reopen.Count) { Start-Process -FilePath $code -ArgumentList $reopen } else { Start-Process -FilePath $code }
        Write-Log 'VS Code reopened.'
    }
}
Start-Sleep -Seconds 8
exit $exitCode
