#!/usr/bin/env bash
# Falla si algún archivo de texto versionado supera el máximo de líneas (CLAUDE.md: 400).
# Uso: bash scripts/check-file-size.sh [máximo]
set -euo pipefail

max="${1:-400}"
cd "$(git rev-parse --show-toplevel)"

violations=0
while IFS= read -r file; do
  case "$file" in
    *.png|*.jpg|*.jpeg|*.gif|*.ico|*.jar) continue ;;
  esac
  [ -f "$file" ] || continue
  lines=$(wc -l < "$file")
  if [ "$lines" -gt "$max" ]; then
    echo "ERROR: $file tiene $lines líneas (máximo $max)" >&2
    violations=$((violations + 1))
  fi
done < <(git ls-files)

if [ "$violations" -gt 0 ]; then
  exit 1
fi
echo "OK: ningún archivo versionado supera $max líneas."
