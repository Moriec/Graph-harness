#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

if [[ -z "${JAVA_HOME:-}" ]]; then
  printf '%s\n' 'Укажите путь к JDK 25 в переменной JAVA_HOME.' >&2
  exit 1
fi

# Native Windows processes need a Windows path, even when launched from Git Bash.
platform=$(node -p 'process.platform')
if [[ "$platform" == win32 ]]; then
  JAVA_HOME=$(cygpath -am "$JAVA_HOME")
  export JAVA_HOME
fi

java_version=$("$JAVA_HOME/bin/javac" -version 2>&1) || java_version=''
if [[ ! "$java_version" =~ ^javac\ 25([.+-]|$) ]]; then
  printf '%s\n' 'JAVA_HOME должен указывать на установленный JDK 25.' >&2
  exit 1
fi

mvn --batch-mode --no-transfer-progress -f backend/pom.xml -DskipTests package
cd desktop
npm ci
npm run package
