# Copies the JARs of a finished Maven build out of target and verifies the copies.
#
# VS Code's Java extension also builds this repo and overwrites the plugin JAR in target whenever it
# likes. Its JAR can contain an old debugger core, and the language server cannot load it. So run this
# in the same call as Maven, and install only the copies.
#
# Exit code 0: both copies are good. 1: they are not, and nothing is left in the folder.
param(
    [Parameter(Mandatory = $true)][string]$Repo,
    [string]$Folder = "$env:USERPROFILE\.java-debug-backup\staged"
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Get-StreamHash($Stream) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try { return [BitConverter]::ToString($sha.ComputeHash($Stream)).Replace('-', '') } finally { $sha.Dispose() }
}

# The main attributes of the manifest. A line that starts with a space continues the one before.
function Read-Manifest($Zip) {
    $entry = $Zip.GetEntry('META-INF/MANIFEST.MF')
    if (-not $entry) { throw 'it has no manifest' }
    $reader = New-Object System.IO.StreamReader($entry.Open())
    try { $text = $reader.ReadToEnd() } finally { $reader.Dispose() }
    $manifest = @{}
    foreach ($line in ($text -replace '\r?\n ', '') -split '\r?\n') {
        if ($line -match '^([^:]+): (.*)$') { $manifest[$Matches[1]] = $Matches[2] }
    }
    return $manifest
}

function Test-PluginJar($Zip, [string]$CoreJar, [bool]$HasMcp) {
    $manifest = Read-Manifest $Zip
    if ($manifest['Require-Capability'] -notmatch 'osgi\.ee=JavaSE') {
        throw 'Maven did not build it. VS Code''s Java extension has overwritten it in target, so build again'
    }
    foreach ($library in $manifest['Bundle-ClassPath'] -split ',') {
        if ($library -ne '.' -and -not $Zip.GetEntry($library)) { throw "$library is missing in it" }
    }
    $core = $Zip.GetEntry("lib/$(Split-Path $CoreJar -Leaf)")
    if (-not $core) { throw 'the debugger core is missing in it' }
    $stream = $core.Open()
    try { $hash = Get-StreamHash $stream } finally { $stream.Dispose() }
    if ($hash -ne (Get-FileHash -LiteralPath $CoreJar -Algorithm SHA256).Hash) {
        throw 'its debugger core is not the one of this build'
    }
    if ($HasMcp -and -not $Zip.GetEntry('com/microsoft/java/debug/plugin/internal/McpEndpoint.class')) {
        throw 'the endpoint for the MCP server is missing in it'
    }
}

function Test-McpJar($Zip) {
    if ((Read-Manifest $Zip)['Main-Class'] -ne 'com.microsoft.java.debug.mcp.Main') { throw 'it cannot be started' }
}

$staged = @()
try {
    $version = ([xml](Get-Content -LiteralPath (Join-Path $Repo 'pom.xml') -Raw -Encoding UTF8)).project.version
    $hasMcp = Test-Path -LiteralPath (Join-Path $Repo 'com.microsoft.java.debug.mcp\pom.xml')
    New-Item -ItemType Directory -Force -Path $Folder | Out-Null
    Get-ChildItem -LiteralPath $Folder -Filter 'com.microsoft.java.debug.*.jar' | Remove-Item -Force

    foreach ($module in 'plugin', 'mcp') {
        if ($module -eq 'mcp' -and -not $hasMcp) { continue }
        $name = "com.microsoft.java.debug.$module"
        $built = Join-Path $Repo "$name\target\$name-$version.jar"
        if (-not (Test-Path -LiteralPath $built -PathType Leaf)) { throw "The build did not make $built" }
        $copy = Join-Path $Folder "$name-$version.jar"
        $staged += $copy
        Copy-Item -LiteralPath $built -Destination $copy -Force
        # The copy is checked, not the original, because that one can change at any moment.
        try {
            $zip = [System.IO.Compression.ZipFile]::OpenRead($copy)
            try {
                if ($module -eq 'plugin') {
                    Test-PluginJar $zip (Join-Path $Repo "com.microsoft.java.debug.core\target\com.microsoft.java.debug.core-$version.jar") $hasMcp
                } else {
                    Test-McpJar $zip
                }
            } finally { $zip.Dispose() }
        } catch {
            throw "$built is not usable: $($_.Exception.GetBaseException().Message.TrimEnd('.'))."
        }
    }
    foreach ($copy in $staged) { Write-Host "VERIFIED: $copy (SHA256 $((Get-FileHash -LiteralPath $copy).Hash))" }
    if (-not $hasMcp) { Write-Host 'This version of the repo has no MCP server.' }
    exit 0
} catch {
    foreach ($copy in $staged) { Remove-Item -LiteralPath $copy -Force -ErrorAction SilentlyContinue }
    Write-Host "FAILED, nothing is ready to install: $($_.Exception.Message)"
    exit 1
}
