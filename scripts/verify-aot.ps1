# -WinRT runs the WinRT rows instead of the rest: they consume the TestWinRTLibrary package that
# scripts/verify-winrt.sh packs, so that script comes first.
param([switch] $WinRT)

$ErrorActionPreference = 'Stop'

# Child-process PATH only: local Visual Studio installations need not expose vswhere globally.
if ($null -eq (Get-Command vswhere.exe -ErrorAction SilentlyContinue) -and
    -not [string]::IsNullOrEmpty(${env:ProgramFiles(x86)})) {
    $installer = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer'
    if (Test-Path -LiteralPath (Join-Path $installer 'vswhere.exe') -PathType Leaf) {
        $env:PATH = $installer + [IO.Path]::PathSeparator + $env:PATH
    }
}

if ($WinRT) {
    # The cache verify-winrt.sh restores into, so its purge of the local contract package covers this.
    if ([string]::IsNullOrEmpty($env:NUGET_PACKAGES)) {
        $env:NUGET_PACKAGES = Join-Path (Split-Path $PSScriptRoot) 'build\winrt-nuget-packages'
    }
    dotnet publish AotWinRTIntegrationTests -c Release -p:PublishAot=true -o AotWinRTIntegrationTests/bin/publish
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & ./AotWinRTIntegrationTests/bin/publish/AotWinRTIntegrationTests.exe --parallel none
    exit $LASTEXITCODE
}

dotnet publish AotSmokeTest -r win-x64 -c Release -p:PublishAot=true
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& ./AotSmokeTest/bin/Release/net10.0/win-x64/publish/AotSmokeTest.exe
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# Rung 8: the IntegrationTests and LeakTests sources under NativeAOT, one binary each because
# LiveHandles is process-global. The leak binary runs serially whether or not the runner picks
# up xunit.runner.json.
dotnet publish AotIntegrationTests -r win-x64 -c Release -p:PublishAot=true
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& ./AotIntegrationTests/bin/Release/net10.0/win-x64/publish/AotIntegrationTests.exe
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

dotnet publish AotLeakTests -r win-x64 -c Release -p:PublishAot=true
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& ./AotLeakTests/bin/Release/net10.0/win-x64/publish/AotLeakTests.exe --parallel none
exit $LASTEXITCODE
