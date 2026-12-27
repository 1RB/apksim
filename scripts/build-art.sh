#!/bin/bash
# Standalone optional engine. A JDK is enough even in a fresh checkout.
set -euo pipefail
cd "$(dirname "$0")/.."
jdk="${APKSIM_JDK:-${JAVA_HOME:-}}"
if [[ -z "$jdk" && -f work/jdk.path ]]; then read -r jdk < work/jdk.path || true; fi
mkdir -p work
scratch="$(mktemp -d work/art-build.XXXXXXXX)"
trap 'rm -rf "$scratch"' EXIT
mkdir "$scratch/classes"
"${jdk:+$jdk/bin/}javac" -J-XX:TieredStopAtLevel=1 --release 17 -encoding UTF-8 -classpath "$scratch/classes" -d "$scratch/classes" \
  runtime/src/main/java/dev/apksim/{Axml,dex/DexFile}.java art/src/dev/apksim/{,art/}*.java
# Keep the interpreter usable on 17. Only the optional SQLite adapter needs the stable foreign API.
version=$("${jdk:+$jdk/bin/}javac" -version)
if [[ "$version" =~ javac[[:space:]]+([0-9]+) && "${BASH_REMATCH[1]}" -ge 22 ]]; then
  "${jdk:+$jdk/bin/}javac" -J-XX:TieredStopAtLevel=1 --release 22 -encoding UTF-8 -cp "$scratch/classes" -d "$scratch/classes" art/ffm/*.java
else
  echo "JDK 22+ needed for SQLite support, building without SQLite." >&2
fi
"${jdk:+$jdk/bin/}jar" --create --file "$scratch/art.jar" --main-class dev.apksim.art.Main -C "$scratch/classes" .
mv -f "$scratch/art.jar" work/art.jar
echo "Built work/art.jar"
