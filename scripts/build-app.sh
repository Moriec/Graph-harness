#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

# Windows' bash.exe starts WSL. Build the Windows app for a Windows checkout.
git_bash='/mnt/c/Program Files/Git/bin/bash.exe'
if [[ -n "${WSL_DISTRO_NAME:-}" && "$PWD" == /mnt/[a-z]/* && -x "$git_bash" ]]; then
  if "$git_bash" scripts/build-app.sh; then
    exit 0
  else
    status=$?
    if [[ $status == 126 ]]; then
      printf '%s\n' 'WSL не смог запустить Git Bash. Откройте Git Bash и выполните bash scripts/build-app.sh.' >&2
    fi
    exit "$status"
  fi
fi

platform=$(node -p 'process.platform')
find_jdk25() {
  local home version
  for home in "${JAVA_HOME:-}" "${JAVA_HOME_25_X64:-}" \
    "$HOME"/.jdks/*25* '/c/Program Files/Java'/jdk-25* \
    '/c/Program Files/Eclipse Adoptium'/jdk-25* \
    /usr/lib/jvm/*25* /Library/Java/JavaVirtualMachines/*25*/Contents/Home; do
    [[ -n "$home" && -x "$home/bin/javac" && -x "$home/bin/jlink" ]] || continue
    version=$("$home/bin/javac" -version 2>&1) || continue
    [[ "$version" =~ ^javac\ 25([.+-]|$) ]] || continue
    if [[ "$platform" == win32 ]]; then
      cygpath -am "$home"
    else
      printf '%s\n' "$home"
    fi
    return
  done
  return 1
}

if ! JAVA_HOME=$(find_jdk25); then
  printf '%s\n' 'JDK 25 не найден. Укажите путь к нему в JAVA_HOME.' >&2
  exit 1
fi
export JAVA_HOME

mvn --batch-mode --no-transfer-progress -f backend/pom.xml -DskipTests package
cd desktop
npm ci
npm run package
