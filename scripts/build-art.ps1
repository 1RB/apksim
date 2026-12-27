# Build the optional standalone interpreter using only a JDK. Keep the normal runtime off its class path.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$suffix = if ($env:OS -eq 'Windows_NT') { '.exe' } else { '' }
$javac = "javac$suffix"
$jar = "jar$suffix"
if ($env:JAVA_HOME) {
  $javac = Join-Path $env:JAVA_HOME "bin/$javac"
  $jar = Join-Path $env:JAVA_HOME "bin/$jar"
}
foreach ($tool in $javac, $jar) {
  if (-not (Get-Command $tool -CommandType Application -ErrorAction SilentlyContinue)) {
    throw "Missing $tool. Set JAVA_HOME or put a JDK 17 or newer on PATH."
  }
}

$work = Join-Path $root 'work'
$scratch = Join-Path $work ('art-build-' + [guid]::NewGuid().ToString('N'))
$classes = Join-Path $scratch 'classes'
$out = Join-Path $work 'art.jar'
$new = Join-Path $scratch 'art.jar'
$sources = @(Get-ChildItem -LiteralPath (Join-Path $root 'art/src') -Recurse -Filter '*.java' -File |
             Select-Object -ExpandProperty FullName)
$sources += Join-Path $root 'runtime/src/main/java/dev/apksim/Axml.java'
$sources += Join-Path $root 'runtime/src/main/java/dev/apksim/dex/DexFile.java'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
try {
  & $javac --release 17 -encoding UTF-8 -classpath $classes -d $classes @sources
  if ($LASTEXITCODE -ne 0) { throw 'Compilation of the local DEX interpreter failed.' }
  if ((& $javac -version) -match 'javac\s+(\d+)' -and [int]$Matches[1] -ge 22) {
    $sqlite = Join-Path $root 'art/ffm/Sqlite.java'
    & $javac --release 22 -encoding UTF-8 -classpath $classes -d $classes $sqlite
    if ($LASTEXITCODE -ne 0) { throw 'Compilation of the SQLite adapter failed.' }
  } else {
    Write-Host 'JDK 22+ needed for SQLite support, building without SQLite.'
  }
  & $jar --create --file $new --main-class dev.apksim.art.Main -C $classes .
  if ($LASTEXITCODE -ne 0) { throw 'Creating art.jar failed.' }
  Move-Item -Force -LiteralPath $new -Destination $out
  Write-Host "Built $out"
} finally {
  Remove-Item -Recurse -Force -LiteralPath $scratch
}
