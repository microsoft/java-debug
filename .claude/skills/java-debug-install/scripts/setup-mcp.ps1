# Sets up the MCP server, with which Claude Code can take part in debug sessions of VS Code.
#
# With -Jar and -Java:
#   1. copies the JAR to a folder outside of the repo and tries it
#   2. registers it with Claude Code as "java-debug", for all projects of the user
#   3. adds -Djava.debug.mcp.enabled=true to the VS Code setting java.jdt.ls.vmargs
# With -Remove: takes all of that back.
# With -Check: only says what is set up, and changes nothing.
#
# Every step can be repeated. Exit code 0: done. 1: something is missing, and the output says what.
param(
    [string]$Jar,
    [string]$Java,
    [switch]$Remove,
    [switch]$Check,
    [string]$Folder = "$env:USERPROFILE\java-debug-mcp",
    [string]$SettingsFile = "$env:APPDATA\Code\User\settings.json",
    [string]$ExtensionsFolder = "$env:USERPROFILE\.vscode\extensions",
    [string]$BackupFolder = "$env:USERPROFILE\.java-debug-backup",
    [string]$EndpointFolder = "$env:USERPROFILE\.java-debug-mcp"
)

$ErrorActionPreference = 'Stop'
$ServerName = 'java-debug'
$JarPrefix = 'com.microsoft.java.debug.mcp-'
$SettingName = 'java.jdt.ls.vmargs'
$Flag = '-Djava.debug.mcp.enabled=true'
$FlagPattern = '-Djava\.debug\.mcp\.enabled=[^\s"\\]*'

function Write-Log([string]$Message) {
    $line = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $Message"
    Write-Host $line
    # The log of the installation, because a restart of VS Code ends the Claude session that would report this.
    if (-not $Check) { Add-Content -LiteralPath (Join-Path $BackupFolder 'last-install.log') -Value $line -Encoding UTF8 }
}

# ---- The server's JAR

# Asks the server for its tools, as Claude Code does when it starts one.
function Test-Server([string]$ServerJar) {
    $messages = '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"setup","version":"1"}}}',
        '{"jsonrpc":"2.0","method":"notifications/initialized"}',
        '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
    $answer = ($messages | & $Java -jar $ServerJar) -join "`n"
    if ($answer -notmatch '"name":"get_state"') { throw "The MCP server does not answer. Tried: $Java -jar $ServerJar" }
}

# A running server locks its JAR, so each build gets a file of its own.
function Install-Server {
    New-Item -ItemType Directory -Force -Path $Folder | Out-Null
    $hash = (Get-FileHash -LiteralPath $Jar -Algorithm SHA256).Hash
    $target = Join-Path $Folder ((Split-Path $Jar -Leaf) -replace '\.jar$', "-$($hash.Substring(0, 8).ToLower()).jar")
    if (-not (Test-Path -LiteralPath $target) -or (Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -ne $hash) {
        Copy-Item -LiteralPath $Jar -Destination $target -Force
    }
    Test-Server $target
    Write-Log "MCP server copied and tried: $target"
    return $target
}

# Deletes the JARs of earlier builds. One that a session still uses is locked and stays until the next time.
function Remove-ServerJars([string]$Except) {
    foreach ($file in @(Get-ChildItem -LiteralPath $Folder -Filter "$JarPrefix*.jar" -ErrorAction SilentlyContinue)) {
        if ($file.FullName -eq $Except) { continue }
        try { Remove-Item -LiteralPath $file.FullName -Force } catch { Write-Log "Still in use, so it stays: $($file.FullName)" }
    }
}

# ---- The registration with Claude Code

function Invoke-Claude([string[]]$Arguments) {
    $claude = Get-Command claude -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $claude) { throw 'The command "claude" was not found, so the MCP server cannot be registered.' }
    # In Windows PowerShell, a line on the error stream would otherwise end the script.
    $ErrorActionPreference = 'Continue'
    $output = & $claude.Source @Arguments 2>&1 | Out-String
    return [pscustomobject]@{ Succeeded = $LASTEXITCODE -eq 0; Output = $output.Trim() }
}

# "none", "ours", or "other" if the name belongs to a server that this script did not register.
function Get-Registration {
    $result = Invoke-Claude @('mcp', 'get', $ServerName)
    if (-not $result.Succeeded) {
        if ($result.Output -notmatch 'No MCP server') { throw "Claude Code did not say which MCP servers it has: $($result.Output)" }
        return [pscustomobject]@{ Owner = 'none'; Output = '' }
    }
    $isOurs = $result.Output -match 'Scope:\s*User' -and $result.Output.Contains((Join-Path $Folder $JarPrefix))
    return [pscustomobject]@{ Owner = $(if ($isOurs) { 'ours' } else { 'other' }); Output = $result.Output }
}

function Remove-Registration {
    $result = Invoke-Claude @('mcp', 'remove', '--scope', 'user', $ServerName)
    if (-not $result.Succeeded) { throw "The MCP server could not be removed from Claude Code: $($result.Output)" }
}

function Add-Registration([string]$ServerJar) {
    $current = Get-Registration
    if ($current.Owner -eq 'other') {
        throw "Claude Code already has another MCP server named $ServerName, which was left as it is:`n$($current.Output)"
    }
    if ($current.Owner -eq 'ours') {
        if ($current.Output.Contains("Command: $Java") -and $current.Output.Contains("Args: -jar $ServerJar")) {
            Write-Log "Claude Code already has the MCP server $ServerName."
            return
        }
        Remove-Registration
    }
    $result = Invoke-Claude @('mcp', 'add', '--scope', 'user', $ServerName, '--', $Java, '-jar', $ServerJar)
    if (-not $result.Succeeded) { throw "The MCP server could not be registered with Claude Code: $($result.Output)" }
    Write-Log "Registered with Claude Code: $ServerName"
}

# ---- The setting of VS Code

# The value that the setting has as long as the user doesn't set it, as JSON text without the quotes.
function Get-DefaultArguments {
    $obsolete = ''
    $obsoleteFile = Join-Path $ExtensionsFolder '.obsolete'
    if (Test-Path -LiteralPath $obsoleteFile) { $obsolete = Get-Content -LiteralPath $obsoleteFile -Raw }
    $extension = Get-ChildItem -LiteralPath $ExtensionsFolder -Directory -Filter 'redhat.java-*' |
        Where-Object { $_.Name -match '^redhat\.java-(\d+\.\d+\.\d+)' -and -not "$obsolete".Contains("`"$($_.Name)`"") } |
        Sort-Object { [version]([regex]::Match($_.Name, '\d+\.\d+\.\d+').Value) } | Select-Object -Last 1
    if (-not $extension) { throw 'The VS Code extension "Language Support for Java" was not found.' }
    $package = [System.IO.File]::ReadAllText((Join-Path $extension.FullName 'package.json'))
    $default = [regex]::Match($package, '"java\.jdt\.ls\.vmargs"\s*:\s*\{[^{}]*?"default"\s*:\s*"((?:[^"\\]|\\.)*)"')
    if (-not $default.Success) { throw "The default of $SettingName was not found in $($extension.FullName)." }
    return $default.Groups[1].Value
}

# Settings may contain comments, so the text is edited instead of being parsed and written anew.
function Read-Settings {
    $bytes = [byte[]]@()
    if (Test-Path -LiteralPath $SettingsFile) { $bytes = [System.IO.File]::ReadAllBytes($SettingsFile) }
    $hasBom = $bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF
    $start = $(if ($hasBom) { 3 } else { 0 })
    # Fails for a file that is not UTF-8, instead of damaging it.
    $text = (New-Object System.Text.UTF8Encoding($false, $true)).GetString($bytes, $start, $bytes.Length - $start)
    if (-not $text.Trim()) { $text = "{`r`n}`r`n" }

    $tokens = @([regex]::Matches($text, '(?s)//[^\r\n]*|/\*.*?\*/|"(?:[^"\\]|\\.)*"|[{}\[\]:,]|[^\s{}\[\]:,"/]+') |
        Where-Object { -not $_.Value.StartsWith('//') -and -not $_.Value.StartsWith('/*') })
    if ($tokens.Count -lt 2 -or $tokens[0].Value -ne '{' -or $tokens[$tokens.Count - 1].Value -ne '}') {
        throw "$SettingsFile is not a valid settings file."
    }
    $depth = 0
    $key = -1
    for ($i = 0; $i -lt $tokens.Count; $i++) {
        if ($tokens[$i].Value -in '{', '[') { $depth++ }
        elseif ($tokens[$i].Value -in '}', ']') { $depth-- }
        # If it is there several times, the last one counts for VS Code.
        elseif ($depth -eq 1 -and $tokens[$i].Value -eq "`"$SettingName`"" -and $tokens[$i + 1].Value -eq ':') { $key = $i }
    }
    if ($depth -ne 0) { throw "$SettingsFile is not a valid settings file." }
    return [pscustomobject]@{ Text = $text; HasBom = $hasBom; Tokens = $tokens; Key = $key }
}

function Get-Value($Settings) {
    if ($Settings.Key -lt 0) { return $null }
    $value = $Settings.Tokens[$Settings.Key + 2].Value
    if ($value -eq 'null') { return '' }
    if (-not $value.StartsWith('"')) { throw "The setting $SettingName in $SettingsFile is not a text." }
    return $value.Substring(1, $value.Length - 2)
}

function Write-Settings($Settings, [string]$Text) {
    if (Test-Path -LiteralPath $SettingsFile) {
        Copy-Item -LiteralPath $SettingsFile -Destination (Join-Path $BackupFolder 'vscode-settings.json') -Force
    } else {
        New-Item -ItemType Directory -Force -Path (Split-Path $SettingsFile) | Out-Null
    }
    [System.IO.File]::WriteAllText($SettingsFile, $Text, (New-Object System.Text.UTF8Encoding($Settings.HasBom)))
}

function Set-Value($Settings, [string]$Value) {
    $token = $Settings.Tokens[$Settings.Key + 2]
    Write-Settings $Settings ($Settings.Text.Remove($token.Index, $token.Length).Insert($token.Index, "`"$Value`""))
}

function Enable-Endpoint {
    $settings = Read-Settings
    $value = Get-Value $settings
    if ($null -eq $value) {
        # Setting it replaces the default, so the default has to be repeated.
        $newLine = $(if ($settings.Text.Contains("`r`n") -or -not $settings.Text.Contains("`n")) { "`r`n" } else { "`n" })
        $first = $settings.Tokens[1]
        $indent = '    '
        if ($first.Value -ne '}' -and $settings.Text.Substring(0, $first.Index) -match '\n([ \t]+)$') { $indent = $Matches[1] }
        $property = "$newLine$indent`"$SettingName`": `"$(Get-DefaultArguments) $Flag`""
        if ($first.Value -ne '}') { $property += ',' }
        $end = $settings.Tokens[0].Index + 1
        # Something in the line of the bracket would otherwise end up behind the new line.
        if ($settings.Text.Substring($end) -notmatch '^[ \t]*\r?\n') { $property += $newLine }
        Write-Settings $settings $settings.Text.Insert($end, $property)
    } elseif ($value -match $FlagPattern) {
        $new = $value -replace $FlagPattern, $Flag
        if ($new -ceq $value) {
            Write-Log "The setting $SettingName already contains $Flag"
            return
        }
        Set-Value $settings $new
    } else {
        Set-Value $settings "$value $Flag".Trim()
    }
    if (-not (Test-Endpoint)) { throw "$SettingsFile was changed, but the setting is not in effect. The old file is in $BackupFolder." }
    Write-Log "Added $Flag to $SettingName in $SettingsFile"
}

function Disable-Endpoint {
    $settings = Read-Settings
    $value = Get-Value $settings
    if ($null -eq $value -or $value -notmatch $FlagPattern) {
        Write-Log "The setting $SettingName does not contain the switch for the MCP server."
        return
    }
    $new = ($value -replace "\s*$FlagPattern", '').Trim()
    if ($new -cne (Get-DefaultArguments)) {
        Set-Value $settings $new
    } else {
        # Only the default is left, so the setting is not needed any more.
        $text = $settings.Text
        $last = $settings.Tokens[$settings.Key + 2]
        $end = $last.Index + $last.Length
        $next = $settings.Tokens[$settings.Key + 3]
        $previous = $settings.Tokens[$settings.Key - 1]
        if ($next.Value -eq ',') { $end = $next.Index + 1 }
        $start = $settings.Tokens[$settings.Key].Index
        # Its line goes with it, if there is nothing else in it.
        $before = [regex]::Match($text.Substring(0, $start), '\r?\n[ \t]*$')
        if ($before.Success -and $text.Substring($end) -match '^[ \t]*(\r?\n|$)') { $start = $before.Index }
        $text = $text.Remove($start, $end - $start)
        if ($next.Value -ne ',' -and $previous.Value -eq ',') { $text = $text.Remove($previous.Index, 1) }
        Write-Settings $settings $text
    }
    Write-Log "Removed the switch for the MCP server from $SettingName in $SettingsFile"
}

function Test-Endpoint {
    $value = Get-Value (Read-Settings)
    return $null -ne $value -and $value.Contains($Flag)
}

# ----

function Show-State {
    $registration = Get-Registration
    Write-Host "Registered with Claude Code: $(@{ none = 'no'; ours = 'yes'; other = 'no, the name belongs to another server' }[$registration.Owner])"
    if ($registration.Output) { Write-Host $registration.Output }
    Write-Host "Switched on in the settings of VS Code: $(if (Test-Endpoint) { 'yes' } else { 'no' })"
    # Only VS Code's own language servers, never another Java program. The one that only knows syntax can't debug.
    $servers = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" |
        Where-Object { $_.CommandLine -match '\\extensions\\redhat\.java-' -and $_.CommandLine -notmatch 'syntaxserver|config_ss_win' })
    $enabled = @($servers | Where-Object { $_.CommandLine.Contains($Flag) })
    Write-Host "Java language servers of VS Code that run with the switch: $($enabled.Count) of $($servers.Count)"
    $endpoints = @(Get-ChildItem -LiteralPath $EndpointFolder -Filter 'java-debug-*.json' -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '^java-debug-(\d+)-' -and $servers.ProcessId -contains [int]$Matches[1] })
    Write-Host "Debuggers that wait for the MCP server: $($endpoints.Count)"
}

try {
    if ($Check) {
        Show-State
        exit 0
    }
    New-Item -ItemType Directory -Force -Path $BackupFolder | Out-Null
    if ($Remove) {
        $owner = (Get-Registration).Owner
        if ($owner -eq 'ours') {
            Remove-Registration
            Write-Log "Removed from Claude Code: $ServerName"
        } else {
            Write-Log $(if ($owner -eq 'none') { "Claude Code has no MCP server $ServerName." } else { "The MCP server $ServerName is another one and stays." })
        }
        Disable-Endpoint
        Remove-ServerJars ''
        exit 0
    }
    foreach ($file in $Jar, $Java) {
        if (-not $file -or -not (Test-Path -LiteralPath $file -PathType Leaf)) { throw "File not found: '$file'. -Jar and -Java are needed." }
    }
    $serverJar = Install-Server
    Add-Registration $serverJar
    Enable-Endpoint
    Remove-ServerJars $serverJar
    Write-Log 'MCP SETUP OK'
    exit 0
} catch {
    Write-Log "MCP SETUP FAILED: $($_.Exception.Message)"
    exit 1
}
