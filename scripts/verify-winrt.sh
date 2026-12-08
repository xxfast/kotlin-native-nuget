#!/usr/bin/env bash
set -euo pipefail

# ADR-245 / ADR-246 (issue #623): builds and packs the `kotlin-winrt` fixture (test-winrt-library),
# then runs WinRTIntegrationTests and WinRTLeakTests against the packed TestWinRTLibrary package.
# Separate from scripts/verify.sh until the COM wire lands, so the main gate stays green.
#
# Windows only: the consumers target net10.0-windows10.0.19041.0 and load the real Windows Runtime.
# Elsewhere this script says so and exits 0.
#
# Environment:
#   NUGET_PACKAGES     package cache for every restore here; defaults to build/winrt-nuget-packages
#                      so a purge here never races another worktree's restore (AGENTS.md).
#   WINRT_GRADLE_HEAP  Gradle heap for the pack; defaults to 8g. The mingwX64 debug link of the
#                      whole Windows SDK projection needs it (about 3 minutes at 8g; the release
#                      link needs about 20g, which is why the fixture declares DEBUG only).

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

case "$(uname -s)" in
  MINGW* | MSYS* | CYGWIN*) ;;
  *)
    echo "==> verify-winrt: skipped, the WinRT consumers need a Windows host (uname: $(uname -s))"
    exit 0
    ;;
esac

export NUGET_PACKAGES="${NUGET_PACKAGES:-$ROOT/build/winrt-nuget-packages}"
heap="${WINRT_GRADLE_HEAP:-8g}"

echo "==> Purge the local contract package from $NUGET_PACKAGES and the consumers' outputs"
mkdir -p "$NUGET_PACKAGES"
cache="$(cd "$NUGET_PACKAGES" && pwd)"
test -n "$cache" && test "$cache" != /
rm -rf "$cache/xxfast.kotlin.native.interop"
rm -rf WinRTIntegrationTests/obj WinRTIntegrationTests/bin
rm -rf WinRTLeakTests/obj WinRTLeakTests/bin

echo "==> Contract: pack Xxfast.Kotlin.Native.Interop into build/nuget"
dotnet pack Kotlin.Native.Interop -c Release -o build/nuget

# A single-use daemon: the larger heap must not leave a second long-lived daemon behind.
echo "==> Pack: test-winrt-library (mingwX64 + linuxX64, -Xmx$heap)"
./gradlew --no-daemon "-Dorg.gradle.jvmargs=-Xmx$heap -Dfile.encoding=UTF-8" \
  :test-winrt-library:clean :test-winrt-library:packNuget

echo "==> Behaviour: WinRT consumer tests (dotnet test in WinRTIntegrationTests)"
dotnet test "$ROOT/WinRTIntegrationTests"

# COM reference counts and NugetMarshal.LiveHandles are process-global: the leak rows get their
# own process, as LeakTests does.
echo "==> Leaks: WinRT harness (dotnet test in WinRTLeakTests)"
dotnet test "$ROOT/WinRTLeakTests"

echo "==> verify-winrt complete"
