# Build the optional standalone interpreter using only a JDK. Keep the normal runtime off its class path.
# Usage: .\scripts\build-art.ps1 [-Package DIR]
param(
  [string]$Package = ''
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$suffix = if ($env:OS -eq 'Windows_NT') { '.exe' } else { '' }

function Resolve-BuildJdk {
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
  $candidates.Add((Join-Path (Join-Path $root 'work') 'jdk-24'))
  $javacCmd = Get-Command "javac$suffix" -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
  if ($javacCmd) {
    $binDir = Split-Path -Parent $javacCmd.Source
    $candidates.Add((Split-Path -Parent $binDir))
  }
  $fallback = $null
  foreach ($home in $candidates) {
    if (-not $home) { continue }
    $bin = Join-Path $home 'bin'
    $jc = Join-Path $bin "javac$suffix"
    $jr = Join-Path $bin "jar$suffix"
    $jv = Join-Path $bin "java$suffix"
    if (-not ((Test-Path -LiteralPath $jc -PathType Leaf) -and (Test-Path -LiteralPath $jr -PathType Leaf) -and (Test-Path -LiteralPath $jv -PathType Leaf))) {
      continue
    }
    if (-not $fallback) { $fallback = $home }
    $rel = Join-Path $home 'release'
    if (Test-Path -LiteralPath $rel -PathType Leaf) {
      $text = Get-Content -LiteralPath $rel -Raw
      if ($text -match '(?m)^JAVA_VERSION="(\d+)' -and [int]$Matches[1] -ge 22) {
        return $home
      }
    }
  }
  return $fallback
}

$jdkHome = Resolve-BuildJdk
if ($jdkHome) {
  $binDir = Join-Path $jdkHome 'bin'
  $javac = Join-Path $binDir "javac$suffix"
  $jar = Join-Path $binDir "jar$suffix"
  $java = Join-Path $binDir "java$suffix"
} else {
  $javac = "javac$suffix"
  $jar = "jar$suffix"
  $java = "java$suffix"
}
foreach ($tool in $javac, $jar, $java) {
  if (-not (Get-Command $tool -CommandType Application -ErrorAction SilentlyContinue)) {
    throw "Missing $tool. Set APKSIM_JDK or JAVA_HOME or put a JDK 17 or newer on PATH."
  }
}

$work = Join-Path $root 'work'
$outDir = if ($Package) { $Package } else { $work }
New-Item -ItemType Directory -Force -Path $work, $outDir | Out-Null
$scratch = Join-Path $work ('art-build-' + [guid]::NewGuid().ToString('N'))
$classes = Join-Path $scratch 'classes'
$out = Join-Path $outDir 'art.jar'
$new = Join-Path $scratch 'art.jar'
$sources = @(Get-ChildItem -LiteralPath (Join-Path $root 'art/src') -Recurse -Filter '*.java' -File |
             Select-Object -ExpandProperty FullName)
foreach ($name in 'Axml', 'DeviceProfile', 'NodeSelector', 'JsonOut', 'net/Json', 'net/Conditions', 'video/Mp4', 'video/Mp4Writer', 'video/WebM', 'video/OggOpus', 'video/MediaProbe', 'webview/PageScripts', 'DataSeeds', 'SdcardSeeds') {
  $sources += Join-Path $root "runtime/src/main/java/dev/apksim/$name.java"
}
$sources += Join-Path $root 'runtime/src/main/java/dev/apksim/dex/DexFile.java'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
try {
  # The ARM64 interpreter's memory uses the JDK's own accessors. --release hides them, so that one file is built apart.
  & $javac -source 17 -target 17 '-Xlint:-options' -encoding UTF-8 --add-exports 'java.base/jdk.internal.misc=ALL-UNNAMED' `
    -d $classes (Join-Path $root 'art/raw/ArmRaw.java')
  if ($LASTEXITCODE -ne 0) { throw 'Compilation of the guest memory accessors failed.' }
  # The full list of source paths can exceed CreateProcess's 32K limit. javac treats
  # backslashes inside quotes as escapes. Keep the checkout path out of the file so
  # a non-ASCII home directory works even with JDK 17's system code page.
  $list = Join-Path $scratch 'sources.txt'
  $sources | ForEach-Object { '"' + $_.Substring($root.Length + 1).Replace('\', '/') + '"' } |
    Set-Content -LiteralPath $list -Encoding ascii
  Push-Location -LiteralPath $root
  try {
    & $javac --release 17 -encoding UTF-8 -classpath $classes -d $classes "@$list"
  } finally {
    Pop-Location
  }
  if ($LASTEXITCODE -ne 0) { throw 'Compilation of the local DEX interpreter failed.' }
  $javacVersion = (& $javac -version 2>&1 | Out-String)
  if ($javacVersion -match 'javac\s+(\d+)' -and [int]$Matches[1] -ge 22) {
    $ffmSources = @(Get-ChildItem -LiteralPath (Join-Path $root 'art/ffm') -Filter '*.java' -File |
                    Select-Object -ExpandProperty FullName)
    & $javac --release 22 -encoding UTF-8 -classpath $classes -d $classes @ffmSources
    if ($LASTEXITCODE -ne 0) { throw 'Compilation of the JDK 22 FFM adapters failed.' }
  } else {
    Write-Host 'JDK 22+ needed for SQLite and Windows native memory helpers, building without them.'
  }
  $manifest = Join-Path $scratch 'manifest'
  Set-Content -LiteralPath $manifest -Encoding ascii -Value 'Add-Exports: java.base/jdk.internal.misc'
  # The platform's files one by one, so that the engine reads those an app uses and holds none.
  Copy-Item -Path (Join-Path $root 'art/res/*') -Destination $classes -Recurse -Force
  $res = Join-Path $classes 'dev/apksim/art'
  $framework = Join-Path $res 'framework'
  New-Item -ItemType Directory -Force -Path $framework | Out-Null
  Push-Location -LiteralPath $framework
  try {
    & $jar --extract --file (Join-Path $root 'art/res/dev/apksim/art/framework.zip')
  } finally {
    Pop-Location
  }
  if ($LASTEXITCODE -ne 0) { throw 'Unpacking the platform files failed.' }
  Remove-Item -LiteralPath (Join-Path $res 'framework.zip')
  & $jar --create --file $new --manifest $manifest --main-class dev.apksim.art.Main -C $classes .
  if ($LASTEXITCODE -ne 0) { throw 'Creating art.jar failed.' }
  # Single pictures are read from the middle of this font, so it is stored as it is.
  & $jar --update --no-compress --file $new -C (Join-Path $root 'art/res') dev/apksim/art/fonts/NotoColorEmoji.ttf
  if ($LASTEXITCODE -ne 0) { throw 'Storing the emoji font failed.' }
  # Do not put the service plugin adapter on the interpreter's class path.
  $adapter = Join-Path $scratch 'adapter'
  $pluginSources = foreach ($dir in 'art/plugin', 'runtime/src/main/java/dev/apksim/plugin') {
    Get-ChildItem -LiteralPath (Join-Path $root $dir) -Recurse -Filter '*.java' -File | Select-Object -ExpandProperty FullName
  }
  & $javac --release 17 -encoding UTF-8 -cp $classes -d $adapter @pluginSources
  if ($LASTEXITCODE -ne 0) { throw 'Compilation of the service plugin adapter failed.' }
  $bridge = Join-Path $scratch 'art-plugin.jar'
  $api = Join-Path $scratch 'art-plugin-api.jar'
  & $jar --create --file $bridge -C $adapter .
  if ($LASTEXITCODE -ne 0) { throw 'Creating art-plugin.jar failed.' }
  & $jar --create --file $api -C $adapter dev/apksim/plugin
  if ($LASTEXITCODE -ne 0) { throw 'Creating art-plugin-api.jar failed.' }
  Move-Item -Force -LiteralPath $api -Destination $outDir
  Move-Item -Force -LiteralPath $bridge -Destination $outDir
  Move-Item -Force -LiteralPath $new -Destination $out
  Write-Host "Built $out"
  $fixtures = 'keyboard', 'view', 'platform' | ForEach-Object { Join-Path $root "testapks/$_-fixture/$_-fixture.apk" }
  if ($Package) {
    # Only class names travel with a release package; each installation dumps its own CDS archive under user state.
    $pkgJava = Join-Path (Join-Path (Join-Path $outDir 'jre') 'bin') "java$suffix"
    $classListJava = if (Test-Path -LiteralPath $pkgJava -PathType Leaf) { $pkgJava } else { $java }
    & $classListJava '-XX:TieredStopAtLevel=1' '-Dapksim.art.classListOnly=true' -cp $out `
      dev.apksim.art.ClassArchive (Join-Path $root 'art/jvm.options') @fixtures
    if ($LASTEXITCODE -ne 0) { throw 'Generating art.classlist for package failed.' }
    $classList = Join-Path $outDir 'art.classlist'
    if (-not (Test-Path -LiteralPath $classList -PathType Leaf) -or (Get-Item -LiteralPath $classList).Length -le 0) {
      throw "Missing or empty $classList"
    }
    return
  }
  # Its classes as this JDK lays them out: less memory for each app, and an earlier first frame. Not needed to run.
  & $java '-XX:TieredStopAtLevel=1' -cp $out dev.apksim.art.ClassArchive (Join-Path $root 'art/jvm.options') @fixtures
  if ($LASTEXITCODE -ne 0) { Write-Warning 'No class archive: apps start slower and use more memory.' }
} finally {
  Remove-Item -Recurse -Force -LiteralPath $scratch
}
