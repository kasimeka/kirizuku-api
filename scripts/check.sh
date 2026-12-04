#!/usr/bin/env bash
# Every local check, in the Nix dev shell; stops at the first failure.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

if [[ -z "${KIRIZUKU_API_CHECK_IN_DEV_SHELL:-}" ]]; then
  KIRIZUKU_API_CHECK_IN_DEV_SHELL=1 exec nix develop --command "${BASH_SOURCE[0]}" "$@"
fi

readonly allowed_licences=Apache-2.0,MIT,BSD-2-Clause,BSD-3-Clause,0BSD,ISC

work=$(mktemp -d)
readonly work
current="setup"

finish() {
  local -r status=$?
  rm -rf "${work}"
  if ((status == 0)); then
    printf '\nAll checks passed.\n'
  else
    printf '\nFAILED (exit %d): %s\n' "${status}" "${current}" >&2
  fi
}
trap finish EXIT

step() {
  current=$1
  printf '\n==> %s\n' "${current}"
}

step "Formatting (ktfmt, shfmt, nixfmt)"
git ls-files -co --exclude-standard -z '*.kt' '*.kts' \
  | xargs -0 ktfmt --kotlinlang-style --enable-editorconfig --dry-run --set-exit-if-changed --quiet
git ls-files -co --exclude-standard -z '*.sh' | xargs -0 shfmt -d
nixfmt --check flake.nix

step "Shell (shellcheck)"
git ls-files -co --exclude-standard -z '*.sh' | xargs -0 shellcheck --enable=all

step "Kotlin and Android (detekt, lint, unit tests)"
gradle check

step "Release build"
gradle assembleRelease

step "Unused dependencies (dependency-analysis)"
gradle --init-script scripts/dependency-analysis.init.gradle.kts -Pkotlin.compiler.execution.strategy=in-process buildHealth \
  || {
    cat build/reports/dependency-analysis/build-health-report.txt
    exit 1
  }

# Only what ships: the slices' release runtime classpaths, as resolved now, in the lockfile format osv-scanner reads.
step "Advisories and licences of shipped dependencies (osv-scanner)"
for project in $(gradle -q projects | sed -nE "s/.*--- Project '(:[a-z]+)'.*/\1/p"); do
  gradle -q "${project}:dependencies" --configuration releaseRuntimeClasspath
done \
  | sed -nE 's/.*--- ([^: ]+:[^: ]+):([^ ]+)( -> ([^ ]+))?.*/\1:\2 \4/p' \
  | awk '{ split($1, c, ":"); v = ($2 != "") ? $2 : c[3]; print c[1] ":" c[2] ":" v "=releaseRuntimeClasspath" }' \
  | sort -u >"${work}/gradle.lockfile"
if [[ -s "${work}/gradle.lockfile" ]]; then
  osv-scanner scan source --licenses="${allowed_licences}" --lockfile "${work}/gradle.lockfile"
fi
