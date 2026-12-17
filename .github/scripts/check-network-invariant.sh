#!/usr/bin/env bash
# Enforces the committed NETWORK invariant:
#   - branch `main`     -> mainnet (the release branch carries real funds;
#                         testnet debug APKs come from a LOCAL uncommitted
#                         flip, never a committed one)
#   - other branches    -> not enforced: feature/QA branches keep the network
#                         they were cut for (e.g. v0.5.0 is a testnet QA line)
# Usage: check-network-invariant.sh [branch]   (falls back to CI env vars)
set -euo pipefail

branch="${1:-${GITHUB_REF_NAME:-}}"
if [[ -z "$branch" && -n "${GITHUB_BASE_REF:-}" ]]; then
  branch="$GITHUB_BASE_REF"
fi
if [[ -z "$branch" ]]; then
  echo "No branch in context; skipping NETWORK invariant check"
  exit 0
fi
if [[ "$branch" != "main" ]]; then
  echo "NETWORK invariant applies to 'main' only; skipping on '$branch'"
  exit 0
fi

value="$(grep -oE 'buildConfigField\("String", "NETWORK", "\\"[a-z]+\\""\)' \
  android/app/build.gradle.kts | grep -oE '(mainnet|testnet)' | head -1)"

expected="mainnet"
if [[ "$value" != "$expected" ]]; then
  echo "NETWORK invariant violated on '$branch': expected '$expected', found '${value:-<none>}'"
  exit 1
fi
echo "NETWORK invariant OK on '$branch': $value"
