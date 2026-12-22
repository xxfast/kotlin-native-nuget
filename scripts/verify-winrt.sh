#!/usr/bin/env bash
set -euo pipefail

# ADR-245 / ADR-246 (issue #623): builds and packs the `kotlin-winrt` fixture (test-winrt-library),
# then runs WinRTIntegrationTests (CsWinRT 2.x), its CsWinRT 3.0 twin WinRTIntegrationTests3,
# WinRTFloorTests (plain net10.0, below the gate) and WinRTLeakTests against the packed
# TestWinRTLibrary package. The NativeAOT run of the same rows is `scripts/verify-aot.ps1 -WinRT`.
# scripts/verify.sh runs it last on a Windows host; it also runs on its own.
#
# Windows only: the consumers target net10.0-windows10.0.19041.0 (the twin
# net10.0-windows10.0.26100.1) and load the real Windows Runtime.
# Elsewhere this script says so and exits 0.
#
# Environment:
#   NUGET_PACKAGES     package cache for every restore here; defaults to build/winrt-nuget-packages
#                      so a purge here never races another worktree's restore (AGENTS.md).
#   WINRT_GRADLE_HEAP  Gradle heap for the pack; defaults to 8g. The mingwX64 debug link of the
#                      whole Windows SDK projection needs it (about 3 minutes at 8g; the release
#                      link needs about 20g, which is why the fixture declares DEBUG only).
#                      Measured on the pack: the heap peaks at 4.6 GB and the whole JVM at
#                      10.7 GB (the link's native memory is outside the heap), so a 16 GB host
#                      should stop its other Gradle daemons first, as the CI leg does.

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
rm -rf WinRTIntegrationTests3/obj WinRTIntegrationTests3/bin
rm -rf WinRTFloorTests/obj WinRTFloorTests/bin
rm -rf WinRTLeakTests/obj WinRTLeakTests/bin

echo "==> Contract: pack Xxfast.Kotlin.Native.Interop into build/nuget"
dotnet pack Kotlin.Native.Interop -c Release -o build/nuget

# A single-use daemon: the larger heap must not leave a second long-lived daemon behind.
echo "==> Pack: test-winrt-library (mingwX64 + linuxX64, -Xmx$heap)"
./gradlew --no-daemon "-Dorg.gradle.jvmargs=-Xmx$heap -Dfile.encoding=UTF-8" \
  :test-winrt-library:clean :test-winrt-library:packNuget

# The pack staged the real two-producer output (nugetStageInterop) and compiled it on net10.0 and
# both gate branches (nugetCompileInterop); this pins that the staged file is the gated superset.
staged=test-winrt-library/build/nuget-staged/Interop.cs
gated() {
  grep -q '^#if WINDOWS10_0_19041_0_OR_GREATER' "$staged" && grep -q 'KNNUGETWINRT001' "$staged" ||
    { echo "verify-winrt: $staged is not the gated WinRT superset" >&2; exit 1; }
}
echo "==> Staging: the two-producer superset gates every WinRT member"
gated

echo "==> Behaviour: WinRT consumer tests (dotnet test in WinRTIntegrationTests)"
dotnet test "$ROOT/WinRTIntegrationTests" -- RunConfiguration.TreatNoTestsAsError=true

# The same rows on CsWinRT 3.0, as an executable (the project file says why). Its exit code is
# the result.
echo "==> Behaviour: the same rows on CsWinRT 3.0 (dotnet run in WinRTIntegrationTests3)"
dotnet run --project "$ROOT/WinRTIntegrationTests3"

# The same package on a consumer the gate leaves out: what every producer exports, and no more.
echo "==> Floor: the superset on plain net10.0 (dotnet test in WinRTFloorTests)"
dotnet test "$ROOT/WinRTFloorTests" -- RunConfiguration.TreatNoTestsAsError=true

# COM reference counts and NugetMarshal.LiveHandles are process-global: the leak rows get their
# own process, as LeakTests does.
echo "==> Leaks: WinRT harness (dotnet test in WinRTLeakTests)"
dotnet test "$ROOT/WinRTLeakTests" -- RunConfiguration.TreatNoTestsAsError=true

# ADR-246 rule (a): with no Linux producer to compare against, the `winrt` tag alone gates, so the
# Windows producer staged alone still compiles for a net10.0 consumer. Last, because it restages
# the fixture; KSP is up to date and nothing links.
echo "==> Single producer: the Windows producer staged alone (net10.0 and both gate branches)"
./gradlew :test-winrt-library:nugetCompileInterop -Pwinrt.singleProducer=true
gated

echo "==> verify-winrt complete"
