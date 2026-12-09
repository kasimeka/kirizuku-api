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

targets=(aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android)

step "Formatting (ktfmt, rustfmt, clang-format, shfmt, nixfmt)"
cargo fmt --all --check
git ls-files -co --exclude-standard -z 'kish/src/main/cpp/*.cpp' 'kish/src/main/cpp/*.h' \
  | xargs -0 clang-format --dry-run --Werror
git ls-files -co --exclude-standard -z '*.kt' '*.kts' \
  | xargs -0 ktfmt --kotlinlang-style --enable-editorconfig --dry-run --set-exit-if-changed --quiet
git ls-files -co --exclude-standard -z '*.sh' | xargs -0 shfmt -d
nixfmt --check flake.nix

step "Shell (shellcheck)"
git ls-files -co --exclude-standard -z '*.sh' | xargs -0 shellcheck --enable=all

# From the workspace root, so its .cargo/config.toml applies; host-clippy and host-test are its aliases.
step "Rust (clippy for every ABI and the host tests, host tests, cargo deny, cargo machete)"
for target in "${targets[@]}"; do
  cargo clippy --target "${target}" --target-dir target/clippy -- -D warnings
done
cargo host-clippy -- -D warnings
cargo host-test
cargo deny check
cargo machete

step "Kotlin and Android (detekt, lint, unit tests)"
gradle check

step "Native dependencies (one ABI's native build; nothing beyond Android's libc, libm, libdl and liblog)"
gradle -Pandroid.injected.build.abi=arm64-v8a :kish:externalNativeBuildDebug
host=$(uname -s)
readelf="${ANDROID_NDK_ROOT:?the dev shell sets it}/toolchains/llvm/prebuilt/${host,,}-x86_64/bin/llvm-readelf"
found=$(find kish/build/intermediates/cxx/Debug -path '*/obj/*' -name '*.so')
mapfile -t natives <<<"${found}"
[[ -n ${found} ]]
for native in "${natives[@]}"; do
  needed=$("${readelf}" --dynamic "${native}" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')
  unexpected=$(grep -vxE 'lib(c|m|dl|log)\.so' <<<"${needed}" || true)
  if [[ -n ${unexpected} ]]; then
    printf '%s depends on %s\n' "${native}" "${unexpected}" >&2
    exit 1
  fi
done

step "Unused dependencies (dependency-analysis)"
gradle --init-script scripts/dependency-analysis.init.gradle.kts -Pkotlin.compiler.execution.strategy=in-process buildHealth \
  || {
    cat build/reports/dependency-analysis/build-health-report.txt
    exit 1
  }

# Only what ships: the slices' release runtime classpaths, as resolved now, in the lockfile format osv-scanner reads.
step "Advisories and licences of shipped dependencies (osv-scanner)"
projects=$(gradle -q projects)
sed -nE "s/.*--- Project '(:[a-z]+)'.*/\1/p" <<<"${projects}" \
  | while read -r project; do
    gradle -q "${project}:dependencies" --configuration releaseRuntimeClasspath
  done \
  | sed -nE 's/.*--- ([^: ]+:[^: ]+):([^ ]+)( -> ([^ ]+))?.*/\1:\2 \4/p' \
  | awk '{ split($1, c, ":"); v = ($2 != "") ? $2 : c[3]; print c[1] ":" c[2] ":" v "=releaseRuntimeClasspath" }' \
  | sort -u >"${work}/gradle.lockfile"
if [[ -s "${work}/gradle.lockfile" ]]; then
  osv-scanner scan source --licenses="${allowed_licences}" --lockfile "${work}/gradle.lockfile"
fi
