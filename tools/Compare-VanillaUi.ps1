<#
.SYNOPSIS
    Shows what changed in the vanilla Hytale inventory UI since the last saved snapshot.

.DESCRIPTION
    Copies the vanilla client files CustomInventory mirrors (inventory page, HUD, shared
    styles, the server-side Common/UI/Custom styles from Assets.zip and the en-US language
    keys) into a staging folder, compares them with the snapshot in .vanilla-ui, and prints:

      - added, removed and changed files;
      - for changed .ui files: element ids (#Name), style definitions (@Name) and
        textures that appeared or disappeared;
      - textures that changed and that the mod also ships under the same name;
      - language keys that were added, removed or reworded, marking the ones the mod uses.

    The first run only saves the snapshot. After a game update, run it again to see the
    report, then run it with -Update to accept the new files as the next baseline.

.PARAMETER Update
    After the report, replace the snapshot with the current game files.

.PARAMETER ShowDiff
    Also print a line-by-line diff of every changed text file (needs git).

.PARAMETER GameDir
    The game folder that holds Client, Server and Assets.zip.

.PARAMETER SnapshotDir
    Where the snapshot is kept. Defaults to .vanilla-ui at the repository root.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools\Compare-VanillaUi.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools\Compare-VanillaUi.ps1 -ShowDiff -Update
#>
[CmdletBinding()]
param(
    [switch]$Update,
    [switch]$ShowDiff,
    [string]$GameDir = (Join-Path $env:APPDATA 'Hytale\install\release\package\game\latest'),
    [string]$SnapshotDir
)

Set-StrictMode -Version 2
$ErrorActionPreference = 'Stop'

# $PSScriptRoot is empty while Windows PowerShell 5.1 evaluates parameter defaults.
$RepoRoot = Split-Path $PSScriptRoot -Parent
if (-not $SnapshotDir) { $SnapshotDir = Join-Path $RepoRoot '.vanilla-ui' }
$ModResources = Join-Path $RepoRoot 'src\main\resources'
$Interface = Join-Path $GameDir 'Client\Data\Game\Interface'
$LanguageFile = Join-Path $GameDir 'Client\Data\Shared\Language\en-US\client.lang'
$AssetsZip = Join-Path $GameDir 'Assets.zip'
$ServerJar = Join-Path $GameDir 'Server\HytaleServer.jar'

# Folders copied whole, relative to Client\Data\Game\Interface.
$TrackedFolders = @('InGame\Pages\Inventory', 'InGame\Hud', 'InGame\Tooltips')
# Single files, relative to Client\Data\Game\Interface.
$TrackedFiles = @('Common.ui', 'Sounds.ui', 'Common\Container.ui', 'InGame\Common.ui',
                  'InGame\GamePageNavigation.ui', 'InGame\GamePageNavigationButton.ui')
# Entries copied from Assets.zip: the styles a server-sent page can import.
$TrackedZipPrefix = 'Common/UI/Custom/'
# Language keys kept from client.lang (every key the mod references is kept as well).
$TrackedKeyPrefixes = @('inventory.', 'gamePageNavigation.', 'hud.')

function Write-Section([string]$Title) {
    Write-Host ''
    Write-Host "== $Title ==" -ForegroundColor Cyan
}

function Get-RelativePath([string]$Root, [string]$Path) {
    $rootFull = (Resolve-Path -LiteralPath $Root).Path.TrimEnd('\') + '\'
    return $Path.Substring($rootFull.Length).Replace('\', '/')
}

function Get-GameVersion {
    if (-not (Test-Path -LiteralPath $ServerJar)) { return 'unknown' }
    $zip = [System.IO.Compression.ZipFile]::OpenRead($ServerJar)
    try {
        $entry = $zip.GetEntry('META-INF/MANIFEST.MF')
        if ($null -eq $entry) { return 'unknown' }
        $reader = New-Object System.IO.StreamReader($entry.Open())
        try { $manifest = $reader.ReadToEnd() } finally { $reader.Dispose() }
        $match = [regex]::Match($manifest, '(?m)^Implementation-Version:\s*(\S+)')
        if ($match.Success) { return $match.Groups[1].Value }
        return 'unknown'
    } finally { $zip.Dispose() }
}

# Reads a .lang file into an ordered key -> value map, joining "\"-continued lines.
function Read-LangFile([string]$Path) {
    $entries = [ordered]@{}
    $key = $null
    $value = $null
    foreach ($line in [System.IO.File]::ReadAllLines($Path, [System.Text.Encoding]::UTF8)) {
        if ($null -ne $key) {
            $value += "`n" + $line
        } else {
            if ($line -match '^\s*(#|$)') { continue }
            $separator = $line.IndexOf('=')
            if ($separator -lt 0) { continue }
            $key = $line.Substring(0, $separator).Trim()
            $value = $line.Substring($separator + 1).Trim()
        }
        if (-not $value.EndsWith('\')) {
            $entries[$key] = $value
            $key = $null
        }
    }
    if ($null -ne $key) { $entries[$key] = $value }
    return $entries
}

function Get-ModLangKeys {
    $keys = New-Object 'System.Collections.Generic.HashSet[string]'
    $roots = @($ModResources, (Join-Path $RepoRoot 'src\main\java')) | Where-Object { Test-Path -LiteralPath $_ }
    foreach ($file in Get-ChildItem -LiteralPath $roots -Recurse -File -Include '*.ui', '*.java') {
        $text = [System.IO.File]::ReadAllText($file.FullName)
        foreach ($match in [regex]::Matches($text, '["%]client\.([A-Za-z0-9_.]+[A-Za-z0-9_])')) {
            [void]$keys.Add($match.Groups[1].Value)
        }
    }
    return ,$keys
}

function Copy-VanillaFiles([string]$Destination, $ModKeys) {
    foreach ($folder in $TrackedFolders) {
        $source = Join-Path $Interface $folder
        if (-not (Test-Path -LiteralPath $source)) { Write-Warning "Not found: $source"; continue }
        foreach ($file in Get-ChildItem -LiteralPath $source -Recurse -File) {
            $target = Join-Path $Destination ('Client\' + (Get-RelativePath $Interface $file.FullName))
            New-Item -ItemType Directory -Force -Path (Split-Path $target -Parent) | Out-Null
            Copy-Item -LiteralPath $file.FullName -Destination $target
        }
    }
    foreach ($relative in $TrackedFiles) {
        $source = Join-Path $Interface $relative
        if (-not (Test-Path -LiteralPath $source)) { Write-Warning "Not found: $source"; continue }
        $target = Join-Path $Destination ('Client\' + $relative)
        New-Item -ItemType Directory -Force -Path (Split-Path $target -Parent) | Out-Null
        Copy-Item -LiteralPath $source -Destination $target
    }

    if (Test-Path -LiteralPath $AssetsZip) {
        $zip = [System.IO.Compression.ZipFile]::OpenRead($AssetsZip)
        try {
            foreach ($entry in $zip.Entries) {
                if (-not $entry.FullName.StartsWith($TrackedZipPrefix) -or $entry.FullName.EndsWith('/')) { continue }
                $target = Join-Path $Destination ('Assets\' + $entry.FullName.Replace('/', '\'))
                New-Item -ItemType Directory -Force -Path (Split-Path $target -Parent) | Out-Null
                [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $target, $true)
            }
        } finally { $zip.Dispose() }
    } else { Write-Warning "Not found: $AssetsZip" }

    if (Test-Path -LiteralPath $LanguageFile) {
        $lines = New-Object System.Collections.Generic.List[string]
        $entries = Read-LangFile $LanguageFile
        foreach ($key in ($entries.Keys | Sort-Object)) {
            $tracked = $ModKeys.Contains($key)
            foreach ($prefix in $TrackedKeyPrefixes) { if ($key.StartsWith($prefix)) { $tracked = $true } }
            if ($tracked) { $lines.Add("$key = $($entries[$key])") }
        }
        $target = Join-Path $Destination 'Language\en-US\client.lang'
        New-Item -ItemType Directory -Force -Path (Split-Path $target -Parent) | Out-Null
        [System.IO.File]::WriteAllLines($target, $lines, (New-Object System.Text.UTF8Encoding($false)))
    } else { Write-Warning "Not found: $LanguageFile" }
}

function Get-FileHashes([string]$Root) {
    $hashes = @{}
    foreach ($file in Get-ChildItem -LiteralPath $Root -Recurse -File) {
        $relative = Get-RelativePath $Root $file.FullName
        if ($relative -eq 'version.txt') { continue }
        $hashes[$relative] = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash
    }
    return $hashes
}

function Get-Tokens([string]$Path, [string]$Pattern, [int]$Group) {
    $set = New-Object 'System.Collections.Generic.HashSet[string]'
    if (-not (Test-Path -LiteralPath $Path)) { return ,$set }
    $text = [System.IO.File]::ReadAllText($Path)
    $text = [regex]::Replace($text, '(?m)//.*$', '')
    foreach ($match in [regex]::Matches($text, $Pattern)) { [void]$set.Add($match.Groups[$Group].Value) }
    return ,$set
}

function Write-SetChange([string]$Label, $Old, $New) {
    $added = @($New | Where-Object { -not $Old.Contains($_) } | Sort-Object)
    $removed = @($Old | Where-Object { -not $New.Contains($_) } | Sort-Object)
    if ($added.Count -gt 0) { Write-Host ("      + {0}: {1}" -f $Label, ($added -join ', ')) -ForegroundColor Green }
    if ($removed.Count -gt 0) { Write-Host ("      - {0}: {1}" -f $Label, ($removed -join ', ')) -ForegroundColor Red }
}

function Write-UiChanges([string]$OldPath, [string]$NewPath) {
    # Element ids, skipping colours such as #b4c8c9 or #ffffff.
    $idPattern = '#(?![0-9a-fA-F]{3,8}\b)([A-Za-z][A-Za-z0-9_]*)'
    Write-SetChange 'ids' (Get-Tokens $OldPath $idPattern 1) (Get-Tokens $NewPath $idPattern 1)
    $definitionPattern = '(?m)^\s*@([A-Za-z][A-Za-z0-9_]*)\s*='
    Write-SetChange 'definitions' (Get-Tokens $OldPath $definitionPattern 1) (Get-Tokens $NewPath $definitionPattern 1)
    $texturePattern = '"([^"]+\.png)"'
    Write-SetChange 'textures' (Get-Tokens $OldPath $texturePattern 1) (Get-Tokens $NewPath $texturePattern 1)
}

function Get-ModTextureNames {
    $names = @{}
    $textures = Join-Path $ModResources 'Common\UI\Custom'
    if (-not (Test-Path -LiteralPath $textures)) { return $names }
    foreach ($file in Get-ChildItem -LiteralPath $textures -Recurse -File -Filter '*.png') {
        $relative = Get-RelativePath $RepoRoot $file.FullName
        if ($names.ContainsKey($file.Name)) { $names[$file.Name] += @($relative) } else { $names[$file.Name] = @($relative) }
    }
    return $names
}

function Get-ModCommonDefinitions {
    # Definitions the mod imports from Common/UI/Custom/Common.ui (written $C.@Name).
    $set = New-Object 'System.Collections.Generic.HashSet[string]'
    $ui = Join-Path $ModResources 'Common\UI\Custom'
    if (-not (Test-Path -LiteralPath $ui)) { return ,$set }
    foreach ($file in Get-ChildItem -LiteralPath $ui -Recurse -File -Filter '*.ui') {
        $text = [System.IO.File]::ReadAllText($file.FullName)
        $alias = [regex]::Matches($text, '\$([A-Za-z]+)\s*=\s*"(?:\.\./)+Common\.ui"') | ForEach-Object { $_.Groups[1].Value }
        foreach ($name in @($alias)) {
            foreach ($match in [regex]::Matches($text, '\$' + $name + '\.@([A-Za-z0-9_]+)')) { [void]$set.Add($match.Groups[1].Value) }
        }
    }
    return ,$set
}

# --- main -------------------------------------------------------------------------------

Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem

if (-not (Test-Path -LiteralPath $Interface)) {
    Write-Error "Game client files not found under $GameDir. Pass -GameDir <folder with Client, Server and Assets.zip>."
    exit 2
}

$version = Get-GameVersion
$modKeys = Get-ModLangKeys
# Staged beside the snapshot: Move-Item cannot move a folder to another drive.
$SnapshotDir = [System.IO.Path]::GetFullPath($SnapshotDir)
$staging = $SnapshotDir + '.staging-' + [guid]::NewGuid().ToString('N')
New-Item -ItemType Directory -Path $staging | Out-Null

try {
    Write-Host "Reading vanilla files from game $version..."
    Copy-VanillaFiles $staging $modKeys
    Set-Content -LiteralPath (Join-Path $staging 'version.txt') -Value $version -Encoding ASCII

    if (-not (Test-Path -LiteralPath $SnapshotDir)) {
        Move-Item -LiteralPath $staging -Destination $SnapshotDir
        $count = (Get-ChildItem -LiteralPath $SnapshotDir -Recurse -File).Count
        Write-Host "No snapshot yet: saved $count files from game $version to $SnapshotDir as the baseline." -ForegroundColor Yellow
        Write-Host 'Run this again after a game update to see what changed.'
        exit 0
    }

    $oldVersionFile = Join-Path $SnapshotDir 'version.txt'
    $oldVersion = if (Test-Path -LiteralPath $oldVersionFile) { (Get-Content -LiteralPath $oldVersionFile -TotalCount 1).Trim() } else { 'unknown' }
    Write-Host "Snapshot: game $oldVersion    Installed: game $version"

    $old = Get-FileHashes $SnapshotDir
    $new = Get-FileHashes $staging
    $added = @($new.Keys | Where-Object { -not $old.ContainsKey($_) } | Sort-Object)
    $removed = @($old.Keys | Where-Object { -not $new.ContainsKey($_) } | Sort-Object)
    $changed = @($new.Keys | Where-Object { $old.ContainsKey($_) -and $old[$_] -ne $new[$_] } | Sort-Object)
    $langPath = 'Language/en-US/client.lang'

    if ($added.Count + $removed.Count + $changed.Count -eq 0) {
        Write-Host 'No changes in the tracked vanilla files.' -ForegroundColor Green
        exit 0
    }

    $modTextures = Get-ModTextureNames
    $modDefinitions = Get-ModCommonDefinitions

    Write-Section "Files ($($added.Count) added, $($removed.Count) removed, $($changed.Count) changed)"
    foreach ($file in $added) { if ($file -ne $langPath) { Write-Host "  + $file" -ForegroundColor Green } }
    foreach ($file in $removed) { if ($file -ne $langPath) { Write-Host "  - $file" -ForegroundColor Red } }
    foreach ($file in $changed) {
        if ($file -eq $langPath) { continue }
        Write-Host "  ~ $file" -ForegroundColor Yellow
        if ($file.EndsWith('.ui')) {
            Write-UiChanges (Join-Path $SnapshotDir $file) (Join-Path $staging $file)
        }
    }
    foreach ($file in $added) {
        if ($file.EndsWith('.ui')) {
            Write-Host "  new file $file"
            Write-UiChanges (Join-Path $staging '__none__') (Join-Path $staging $file)
        }
    }

    $textureHits = @($added + $removed + $changed | Where-Object { $_.EndsWith('.png') -and $modTextures.ContainsKey(($_ -split '/')[-1]) })
    if ($textureHits.Count -gt 0) {
        Write-Section 'Textures the mod also ships'
        foreach ($file in $textureHits) {
            $state = if ($added -contains $file) { 'added' } elseif ($removed -contains $file) { 'removed' } else { 'changed' }
            Write-Host "  $file ($state)" -ForegroundColor Yellow
            foreach ($copy in $modTextures[($file -split '/')[-1]]) { Write-Host "      mod copy: $copy" }
        }
    }

    $commonUi = 'Assets/Common/UI/Custom/Common.ui'
    if ($changed -contains $commonUi -or $removed -contains $commonUi) {
        $newDefinitions = Get-Tokens (Join-Path $staging $commonUi) '(?m)^\s*@([A-Za-z][A-Za-z0-9_]*)\s*=' 1
        $missing = @($modDefinitions | Where-Object { -not $newDefinitions.Contains($_) } | Sort-Object)
        Write-Section 'Server Common.ui (imported by the mod as $C)'
        if ($missing.Count -gt 0) {
            Write-Host ('  The mod uses definitions that no longer exist: ' + ($missing -join ', ')) -ForegroundColor Red
        } else {
            Write-Host '  Changed, but every definition the mod uses still exists.' -ForegroundColor Green
        }
    }

    if ($added -contains $langPath -or $changed -contains $langPath -or $removed -contains $langPath) {
        $oldLang = if (Test-Path -LiteralPath (Join-Path $SnapshotDir $langPath)) { Read-LangFile (Join-Path $SnapshotDir $langPath) } else { [ordered]@{} }
        $newLang = if (Test-Path -LiteralPath (Join-Path $staging $langPath)) { Read-LangFile (Join-Path $staging $langPath) } else { [ordered]@{} }
        Write-Section 'Language keys (en-US)'
        foreach ($key in ($newLang.Keys | Where-Object { -not $oldLang.Contains($_) } | Sort-Object)) {
            Write-Host "  + $key = $($newLang[$key])" -ForegroundColor Green
        }
        foreach ($key in ($oldLang.Keys | Where-Object { -not $newLang.Contains($_) } | Sort-Object)) {
            $mark = if ($modKeys.Contains($key)) { '   <- USED BY THE MOD' } else { '' }
            Write-Host "  - $key$mark" -ForegroundColor Red
        }
        foreach ($key in ($newLang.Keys | Where-Object { $oldLang.Contains($_) -and $oldLang[$_] -ne $newLang[$_] } | Sort-Object)) {
            $mark = if ($modKeys.Contains($key)) { '   <- used by the mod' } else { '' }
            Write-Host "  ~ $key$mark" -ForegroundColor Yellow
            Write-Host "      was: $($oldLang[$key])"
            Write-Host "      now: $($newLang[$key])"
        }
    }

    if ($ShowDiff) {
        $git = Get-Command git -ErrorAction SilentlyContinue
        if ($null -eq $git) {
            Write-Warning 'git was not found, so -ShowDiff has nothing to run.'
        } else {
            Write-Section 'Line diffs'
            # Relative paths keep the diff headers short.
            Push-Location (Split-Path $SnapshotDir -Parent)
            try {
                $snapshotName = Split-Path $SnapshotDir -Leaf
                $stagingName = Split-Path $staging -Leaf
                foreach ($file in $changed) {
                    if (-not ($file.EndsWith('.ui') -or $file.EndsWith('.lang'))) { continue }
                    & git -c core.autocrlf=false -c core.safecrlf=false --no-pager diff --no-index --color=always --ignore-cr-at-eol `
                        --src-prefix=snapshot/ --dst-prefix=game/ -- "$snapshotName/$file" "$stagingName/$file"
                }
            } finally { Pop-Location }
        }
    }

    if ($Update) {
        Remove-Item -LiteralPath $SnapshotDir -Recurse -Force
        Move-Item -LiteralPath $staging -Destination $SnapshotDir
        Write-Host ''
        Write-Host "Snapshot updated to game $version." -ForegroundColor Yellow
    } else {
        Write-Host ''
        Write-Host 'Run again with -Update to accept these files as the new baseline.'
    }
    exit 1
} finally {
    if (Test-Path -LiteralPath $staging) { Remove-Item -LiteralPath $staging -Recurse -Force }
}
