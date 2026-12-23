#!/usr/bin/env bash
set -euo pipefail

# Full verify sequence for the Kotlin/Native <-> C# bridge generator.
# Run from anywhere; the repo root is resolved from this script's own location.

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

RUN_PLUGIN=false
if [ "$#" -gt 0 ]; then
  if [ "$1" = "--plugin" ]; then
    RUN_PLUGIN=true
  else
    echo "usage: scripts/verify.sh [--plugin]" >&2
    exit 1
  fi
fi

if [ "$#" -gt 1 ]; then
  echo "usage: scripts/verify.sh [--plugin]" >&2
  exit 1
fi

# First because it takes a second. The Writerside build is not here: it needs Docker, so it stays in
# scripts/verify-docs.sh.
echo "==> Docs: the supported-features catalogue (scripts/verify-features.sh)"
bash "$ROOT/scripts/verify-features.sh"

if [ "$RUN_PLUGIN" = true ]; then
  echo "==> Reverse generator and plugin: unit tests (:nuget-plugin:test)"
  ./gradlew :nuget-plugin:test

  echo "==> Published artifacts: publish plugin, processor, runtime and annotations to build/local-repo"
  ./gradlew :nuget-processor:publishAllPublicationsToLocalTestRepository \
    :nuget-runtime:publishAllPublicationsToLocalTestRepository \
    :nuget-annotations:publishAllPublicationsToLocalTestRepository \
    :nuget-plugin:publishAllPublicationsToLocalTestRepository

  # Exercises the maven-coordinate fallback in NugetPlugin that this repo's own builds skip,
  # because here `findProject(":nuget-processor")` always resolves.
  echo "==> Published artifacts: resolve by coordinate (smoke-test)"
  ./gradlew -p smoke-test verifyProcessorResolvesByCoordinate verifyRuntimeResolvesByCoordinate \
    verifyAnnotationsPluginResolvesByCoordinate
fi

echo "==> Purge the fixed-version local contract cache"
# Fixture packages now receive a unique version on every pack, so NuGet resolves each build under
# a new cache key. Keep this purge as a clean-room verification precaution; it is no longer the
# mechanism that prevents fixture packages from going stale.
cache="${NUGET_PACKAGES:-$HOME/.nuget/packages}"
if [ -d "$cache" ]; then
  cache="$(cd "$cache" && pwd)"
  test -n "$cache" && test "$cache" != /
  rm -rf "$cache/xxfast.kotlin.native.interop"
fi

# Consumer projects resolve the new exact fixture version on the next restore, so their existing
# assets files cannot silently retain an older package's contentFiles. Keep the clean output here
# to make the full verification run self-contained.
rm -rf GeneratedBindingsCheck/obj GeneratedBindingsCheck/bin
rm -rf IntegrationTests/obj IntegrationTests/bin
rm -rf LeakTests/obj LeakTests/bin
rm -rf MultiPackageTests/obj MultiPackageTests/bin
rm -rf SharedExceptionTests/obj SharedExceptionTests/bin
rm -rf FirstPublisherConsumer/obj FirstPublisherConsumer/bin
rm -rf SecondPublisherConsumer/obj SecondPublisherConsumer/bin

echo "==> Contract: shared contract API tests and package"
dotnet test ContractTests
dotnet pack Kotlin.Native.Interop -c Release -o build/nuget
bash "$ROOT/scripts/verify-contract-version-ranges.sh"

# ADR-128: the `launchForCSharp` / `collectForCSharp` runtime helpers are ordinary Kotlin/Native
# code, so they are driven in-process here before the link that would only exercise them via C#.
#
# `allTests` compiles and links the test binary of every declared target but can only run the
# host's, so name the host's test task and skip the other three links.
case "$(uname -s)" in
  MINGW* | MSYS*) runtime_test=mingwX64Test ;;
  Darwin) if [ "$(uname -m)" = arm64 ]; then runtime_test=macosArm64Test; else runtime_test=macosX64Test; fi ;;
  Linux) runtime_test=linuxX64Test ;;
  *) runtime_test=allTests ;;
esac
echo "==> Runtime: helper tests (:nuget-runtime:$runtime_test)"
./gradlew ":nuget-runtime:$runtime_test"

echo "==> Pack: both independent Kotlin NuGet publishers"
./gradlew :test-library:clean :test-companion:clean \
  :test-library:packNuget :test-companion:packNuget

# ADR-127: the fixed `nuget_*` ABI now reaches the binary from the `nuget-runtime` klib through
# the plugin's `export()`, not from a regenerated block. This is the check that the export really
# happened, on the linked library rather than on generated text.
echo "==> Pack: runtime exports present in the linked library (scripts/verify-runtime-exports.sh)"
"$ROOT/scripts/verify-runtime-exports.sh"

# ADR-100: forward diagnostics must reach the console on a fresh *and* an incremental packNuget.
# Runs after the pack above, so both of its runs exercise the cached path this feature exists for.
echo "==> Pack: forward diagnostic delivery (scripts/verify-forward-diagnostics.sh)"
"$ROOT/scripts/verify-forward-diagnostics.sh"

# ADR-182 amendment: the reverse report the pack above wrote for test-library's bound dependency.
echo "==> Pack: reverse diagnostics report (verifyReverseDiagnostics)"
./gradlew verifyReverseDiagnostics --console=plain -q

echo "==> Compile: generated bindings as a consumer (net10.0, C# 14, warnings as errors)"
dotnet build GeneratedBindingsCheck

# ADR-150: the fixture's KDoc must reach the documentation XML a consumer's compiler emits, not
# just the text of Interop.cs. One entry is enough here; IntegrationTests/XmlDocTests.cs asserts the
# whole tag mapping.
echo "==> Compile: generated bindings carry XML doc comments (ADR-150)"
grep -q '<member name="M:TestLibrary.Kdoc.BoardingDesk.Book(System.Int32,System.String)">' \
  GeneratedBindingsCheck/obj/Debug/net10.0/GeneratedBindingsCheck.xml

echo "==> Behaviour: C# consumer tests (dotnet test in IntegrationTests)"
cd "$ROOT/IntegrationTests"
dotnet test

# ADR-120's live-handle counter is process-global, so the leak harness runs in its own test
# assembly: sharing a process with the rest of the suite let other tests' cleaners move the count
# mid-measurement, which showed up as CI flakes on rows that mint no handle at all.
echo "==> Leaks: harness (dotnet test in LeakTests)"
cd "$ROOT/LeakTests"
dotnet test

echo "==> Coexistence: independent native runtimes and shared exception identity"
cd "$ROOT"
dotnet test MultiPackageTests
dotnet test SharedExceptionTests

echo "==> AOT: execute NativeAOT with both publishers"
case "$(uname -s)" in
  MINGW* | MSYS*)
    powershell.exe -NoProfile -File "$ROOT/scripts/verify-aot.ps1"
    ;;
  Darwin)
    # On a Homebrew host the ILCompiler link fails with `ld: library 'ssl' not found`: it passes
    # `-lssl -lcrypto -lbrotlienc` and Homebrew's lib directories are not on `ld`'s search path.
    # Prepend whichever of them exist; anything already on LIBRARY_PATH stays after them.
    aot_library_path=""
    for dir in /opt/homebrew/opt/openssl@3/lib /opt/homebrew/opt/brotli/lib /opt/homebrew/lib; do
      if [ -d "$dir" ]; then
        aot_library_path="${aot_library_path:+$aot_library_path:}$dir"
      fi
    done
    if [ -n "${LIBRARY_PATH:-}" ]; then
      aot_library_path="${aot_library_path:+$aot_library_path:}$LIBRARY_PATH"
    fi
    if [ -n "$aot_library_path" ]; then
      export LIBRARY_PATH="$aot_library_path"
    fi
    dotnet publish AotSmokeTest -r osx-arm64 -c Release -p:PublishAot=true
    ./AotSmokeTest/bin/Release/net10.0/osx-arm64/publish/AotSmokeTest
    # Rung 8: the IntegrationTests and LeakTests sources under NativeAOT, one binary each because
    # LiveHandles is process-global; the leak binary runs serially regardless of xunit.runner.json.
    dotnet publish AotIntegrationTests -r osx-arm64 -c Release -p:PublishAot=true
    ./AotIntegrationTests/bin/Release/net10.0/osx-arm64/publish/AotIntegrationTests
    dotnet publish AotLeakTests -r osx-arm64 -c Release -p:PublishAot=true
    ./AotLeakTests/bin/Release/net10.0/osx-arm64/publish/AotLeakTests --parallel none
    ;;
  Linux)
    dotnet publish AotSmokeTest -r linux-x64 -c Release -p:PublishAot=true
    ./AotSmokeTest/bin/Release/net10.0/linux-x64/publish/AotSmokeTest
    # Rung 8, as on Darwin above.
    dotnet publish AotIntegrationTests -r linux-x64 -c Release -p:PublishAot=true
    ./AotIntegrationTests/bin/Release/net10.0/linux-x64/publish/AotIntegrationTests
    dotnet publish AotLeakTests -r linux-x64 -c Release -p:PublishAot=true
    ./AotLeakTests/bin/Release/net10.0/linux-x64/publish/AotLeakTests --parallel none
    ;;
esac

# ADR-245 / ADR-246 (#623): `kotlin-winrt` objects crossing as their CsWinRT projected types. The
# consumers load the real Windows Runtime, so this runs on a Windows host only.
cd "$ROOT"
case "$(uname -s)" in
  MINGW* | MSYS* | CYGWIN*)
    echo "==> WinRT: kotlin-winrt fixture and consumers (scripts/verify-winrt.sh)"
    bash "$ROOT/scripts/verify-winrt.sh"
    echo "==> WinRT: the same rows under NativeAOT (scripts/verify-aot.ps1 -WinRT)"
    powershell.exe -NoProfile -File "$ROOT/scripts/verify-aot.ps1" -WinRT
    ;;
  *)
    echo "==> WinRT: skipped, the WinRT consumers need a Windows host (uname: $(uname -s))"
    ;;
esac

echo "==> Verify complete"
