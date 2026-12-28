#!/usr/bin/env bash
# Build frontend, embed into Spring static resources, and package the JAR with Maven Wrapper + JDK 21.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

# Locate a JDK 21+ if current JAVA_HOME is older
is_java21() { "$1/bin/java" -version 2>&1 | grep -qE '"2[1-9]\.|"1[7-9]\.' && "$1/bin/java" -version 2>&1 | grep -qE '"2[1-9]\.'; }
if [ -z "${JAVA_HOME:-}" ] || ! is_java21 "$JAVA_HOME"; then
  for cand in "$HOME"/.jdks/jdk-21* /usr/lib/jvm/java-21* /opt/homebrew/opt/openjdk@21 /Library/Java/JavaVirtualMachines/*21*/Contents/Home; do
    if [ -x "$cand/bin/java" ]; then export JAVA_HOME="$cand"; break; fi
  done
fi
if [ -z "${JAVA_HOME:-}" ] || ! is_java21 "$JAVA_HOME"; then
  echo "ERROR: JDK 21 not found. Please set JAVA_HOME to a JDK 21+ installation." >&2
  exit 1
fi
export PATH="$JAVA_HOME/bin:$PATH"

cd "$ROOT/frontend"
if [ -f package-lock.json ]; then npm ci; else npm install; fi
npm run build
rm -rf "$ROOT/src/main/resources/static"
mkdir -p "$ROOT/src/main/resources/static"
cp -r "$ROOT/frontend/dist/." "$ROOT/src/main/resources/static/"

cd "$ROOT"
chmod +x ./mvnw
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) cmd //c "mvnw.cmd -B package" ;;
  *) ./mvnw -B package ;;
esac
echo "Built: $ROOT/target/pulseweaver-1.0.0.jar"
echo "Run with JDK 21: java -Xms256m -Xmx512m -XX:+UseG1GC -jar target/pulseweaver-1.0.0.jar"
