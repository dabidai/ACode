param(
    [switch]$Live,
    [ValidateSet('openai', 'anthropic')][string]$Protocol,
    [string]$Model,
    [string]$BaseUrl,
    [switch]$ConfirmUsageSemantics,
    [string]$OutputDirectory = 'target/mcp-benchmark'
)
$ErrorActionPreference = 'Stop'
Push-Location (Split-Path $PSScriptRoot -Parent)
try {
    if ($Live -and (-not $Protocol -or -not $Model -or -not $BaseUrl -or -not $env:ACODE_BENCHMARK_API_KEY)) {
        throw 'Live mode requires Protocol, Model, BaseUrl and ACODE_BENCHMARK_API_KEY.'
    }
    & mvn -q test-compile package -DskipTests
    if ($LASTEXITCODE -ne 0) { throw 'Benchmark build failed.' }
    $benchmarkArgs = @('--output', $OutputDirectory)
    if ($Live) { $benchmarkArgs += @('--live', '--protocol', $Protocol, '--model', $Model, '--base-url', $BaseUrl) }
    if ($Live -and $ConfirmUsageSemantics) { $benchmarkArgs += '--confirm-usage-semantics' }
    & java '-Dlogback.configurationFile=src/test/resources/mcp/benchmark-logback.xml' -cp "target/acode.jar$([IO.Path]::PathSeparator)target/test-classes" com.acode.mcp.McpToolLoadingBenchmark @benchmarkArgs
    if ($LASTEXITCODE -ne 0) { throw 'Benchmark failed; no Token acceptance may be claimed.' }
} finally { Pop-Location }
