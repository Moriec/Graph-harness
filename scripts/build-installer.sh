#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

platform=$(node -p 'process.platform')
case "$platform" in
  win32|darwin) ;;
  *)
    printf '%s\n' 'Сборка установщика поддерживается на Windows и macOS.' >&2
    exit 1
    ;;
esac

bash ./build-app.sh
cd ../desktop
npm run make
