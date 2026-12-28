<#
.SYNOPSIS
  Packages a standalone Windows ART distribution (apksim-VERSION-windows-ARCH.zip).

.DESCRIPTION
  Builds work/art.jar (with JDK 22+ SQLite and Windows native memory helpers), art-plugin jars,
  portable work/art.classlist, apksim.ps1 + apksim.cmd, licenses/notices, automation scripts, and
  (by default) a jlink-linked JRE under work/jre so users need no JDK or Docker installed.
  User state (data slots, CDS archive under %LOCALAPPDATA%\apksim\cache\cds\art.jsa) stays outside
  the installation directory so it can live in a read-only folder or a path with spaces.

  Usage:
    .\scripts\package-windows.ps1 -Version 0.110.0 [-OutDir dist] [-BundleJre:$true] [-DirOnly]
#>
param(
  [Parameter(Mandatory = $true)]
  [string]$Version,
  [string]$OutDir = '',
  [bool]$BundleJre = $true,
  [switch]$DirOnly
)
$ErrorActionPreference = 'Stop'

if ($Version -notmatch '^[0-9A-Za-z][0-9A-Za-z._-]*$') {
  throw "Invalid version '$Version'."
}

$root = Split-Path -Parent $PSScriptRoot
if (-not $OutDir) { $OutDir = Join-Path $root 'dist' }
$suffix = if ($env:OS -eq 'Windows_NT') { '.exe' } else { '' }

function Get-HostArch {
  try {
    $arch = [Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString().ToLowerInvariant()
    if ($arch -eq 'arm64') { return 'arm64' }
    if ($arch -eq 'x64') { return 'x64' }
  } catch {
    # PowerShell 5.1 without RuntimeInformation loaded
  }
  $pa = [string]$env:PROCESSOR_ARCHITECTURE
  if ($pa -match 'ARM64') { return 'arm64' }
  return 'x64'
}

function Resolve-PackageJdk {
  $candidates = New-Object System.Collections.Generic.List[string]
  if ($env:APKSIM_JDK) { $candidates.Add($env:APKSIM_JDK) }
  if ($env:JAVA_HOME) { $candidates.Add($env:JAVA_HOME) }
  $savedPath = Join-Path (Join-Path $root 'work') 'jdk.path'
  if (Test-Path -LiteralPath $savedPath -PathType Leaf) {
    $saved = (Get-Content -LiteralPath $savedPath -TotalCount 1).Trim()
    if ($saved) {
      if ([IO.Path]::IsPathRooted($saved)) { $candidates.Add($saved) }
      else { $candidates.Add((Join-Path $root $saved)) }
    }
  }
  $javacCmd = Get-Command "javac$suffix" -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
  if ($javacCmd) { $candidates.Add((Split-Path -Parent (Split-Path -Parent $javacCmd.Source))) }
  foreach ($home in $candidates) {
    if (-not $home) { continue }
    $bin = Join-Path $home 'bin'
    $jc = Join-Path $bin "javac$suffix"
    $jv = Join-Path $bin "java$suffix"
    $jl = Join-Path $bin "jlink$suffix"
    if (-not ((Test-Path -LiteralPath $jc -PathType Leaf) -and (Test-Path -LiteralPath $jv -PathType Leaf))) { continue }
    if ($BundleJre -and -not (Test-Path -LiteralPath $jl -PathType Leaf)) { continue }
    $rel = Join-Path $home 'release'
    if (Test-Path -LiteralPath $rel -PathType Leaf) {
      $text = Get-Content -LiteralPath $rel -Raw
      if ($text -match '(?m)^JAVA_VERSION="(\d+)' -and [int]$Matches[1] -ge 22) {
        return $home
      }
    }
  }
  throw 'Packaging Windows ART requires a JDK 22+ with jlink (set APKSIM_JDK or JAVA_HOME).'
}

function Write-Utf8NoBom([string]$path, [string]$text) {
  [IO.File]::WriteAllText($path, $text, (New-Object System.Text.UTF8Encoding $false))
}

$jdk = Resolve-PackageJdk
$arch = Get-HostArch
$name = "apksim-$Version-windows-$arch"
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$outFull = (Resolve-Path -LiteralPath $OutDir).ProviderPath
$stage = Join-Path $outFull ('stage-' + [guid]::NewGuid().ToString('N'))
$d = Join-Path $stage $name

try {
  New-Item -ItemType Directory -Force -Path (Join-Path $d 'art'), (Join-Path $d 'scripts'), (Join-Path $d 'work'), (Join-Path $d 'licenses') | Out-Null

  foreach ($file in 'apksim.ps1', 'apksim.cmd', 'LICENSE', 'NOTICE', 'THIRD-PARTY-NOTICES.md', 'README.md') {
    Copy-Item -LiteralPath (Join-Path $root $file) -Destination $d
  }
  Copy-Item -Path (Join-Path (Join-Path $root 'licenses') '*') -Destination (Join-Path $d 'licenses') -Recurse -Force

  foreach ($opt in 'jvm.options', 'jvm-native.options', 'jvm-c2.options') {
    Copy-Item -LiteralPath (Join-Path (Join-Path $root 'art') $opt) -Destination (Join-Path $d 'art')
  }

  $shippedScripts = @(
    'art_jdk.py', 'drive.py', 'ctl.py', 'mcp.py', 'maestro.py', 'ArtMaestro.java',
    'instrument.py', 'affected.py', 'suitetimes.py', 'suites.py', 'capacity.py',
    'workers.py', 'accounting.py', 'coverage.py', 'launch-options.tsv'
  )
  foreach ($s in $shippedScripts) {
    Copy-Item -LiteralPath (Join-Path (Join-Path $root 'scripts') $s) -Destination (Join-Path $d 'scripts')
  }

  $dWork = Join-Path $d 'work'
  if ($BundleJre) {
    $javaExe = Join-Path (Join-Path $jdk 'bin') "java$suffix"
    $jlinkExe = Join-Path (Join-Path $jdk 'bin') "jlink$suffix"
    $modLines = & $javaExe --list-modules
    if ($LASTEXITCODE -ne 0) { throw 'Failed to list JDK modules.' }
    $modules = @($modLines | ForEach-Object { ($_ -split '@', 2)[0].Trim() } |
                 Where-Object { $_ -and $_ -ne 'jdk.jlink' -and $_ -ne 'jdk.jpackage' }) -join ','
    $jlinkArgs = New-Object System.Collections.Generic.List[string]
    $jmods = Join-Path $jdk 'jmods'
    if (Test-Path -LiteralPath $jmods -PathType Container) {
      $jlinkArgs.Add('--module-path')
      $jlinkArgs.Add($jmods)
    }
    $jlinkArgs.Add('--add-modules')
    $jlinkArgs.Add($modules)
    $jlinkArgs.Add('--strip-debug')
    $jlinkArgs.Add('--no-man-pages')
    $jlinkArgs.Add('--no-header-files')
    $jlinkArgs.Add('--output')
    $jlinkArgs.Add((Join-Path $dWork 'jre'))
    & $jlinkExe @jlinkArgs
    if ($LASTEXITCODE -ne 0) { throw 'jlink failed while creating bundled JRE.' }
    Write-Utf8NoBom (Join-Path $dWork 'jdk.path') "work/jre`n"
  }

  $prevJdk = $env:APKSIM_JDK
  $env:APKSIM_JDK = $jdk
  try {
    & (Join-Path (Join-Path $root 'scripts') 'build-art.ps1') -Package $dWork
    if ($LASTEXITCODE -ne 0) { throw 'build-art.ps1 -Package failed.' }
  } finally {
    if ($null -eq $prevJdk) { Remove-Item Env:APKSIM_JDK -ErrorAction SilentlyContinue }
    else { $env:APKSIM_JDK = $prevJdk }
  }

  Write-Utf8NoBom (Join-Path $dWork 'release') "$Version`n"

  foreach ($forbidden in 'art.options', 'art.jsa') {
    if (Test-Path -LiteralPath (Join-Path $dWork $forbidden)) {
      throw "Packaged build must not include work/$forbidden (contains build paths)."
    }
  }

  $py = Get-Command 'python' -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
  if (-not $py) { $py = Get-Command 'python3' -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1 }
  if ($py) {
    & $py.Source -I (Join-Path (Join-Path $root 'scripts') 'notices.py') --package $d windows
    if ($LASTEXITCODE -ne 0) { throw 'notices.py rejected the packaged Windows directory.' }
  }

  if ($DirOnly) {
    $dest = Join-Path $outFull $name
    if (Test-Path -LiteralPath $dest) { Remove-Item -Recurse -Force -LiteralPath $dest }
    Move-Item -LiteralPath $d -Destination $dest
    Write-Output $dest
    return
  }

  $zipPath = Join-Path $outFull "$name.zip"
  $zipTmp = "$zipPath.tmp"
  if (Test-Path -LiteralPath $zipTmp) { Remove-Item -Force -LiteralPath $zipTmp }
  if (Test-Path -LiteralPath $zipPath) { Remove-Item -Force -LiteralPath $zipPath }
  Add-Type -AssemblyName System.IO.Compression.FileSystem
  [IO.Compression.ZipFile]::CreateFromDirectory($stage, $zipTmp, [IO.Compression.CompressionLevel]::Optimal, $false)
  Move-Item -Force -LiteralPath $zipTmp -Destination $zipPath

  $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $zipPath).Hash.ToLowerInvariant()
  $mb = [Math]::Round(((Get-Item -LiteralPath $zipPath).Length / 1MB), 1)
  Write-Output "$hash  $name.zip ($mb MiB)"
} finally {
  if (Test-Path -LiteralPath $stage) { Remove-Item -Recurse -Force -LiteralPath $stage }
}
