param(
    [string]$OllamaUrl = $env:OLLAMA_HOST,
    [string]$Model = $env:OLLAMA_MODEL,
    [ValidateSet("sroie", "cord", "all")]
    [string]$Dataset = "sroie",
    [int]$Limit = 20,
    [ValidateSet("hybrid", "always")]
    [string]$Mode = "hybrid",
    [switch]$TextOnly,
    [int]$TimeoutSec = 120,
    [switch]$ListModels,
    [switch]$Rebuild
)

$ErrorActionPreference = "Stop"

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$benchDir = Join-Path $repoRoot "benchmark"
$dataDir = Join-Path $benchDir "data"
$classesDir = Join-Path $benchDir "target\classes"
$classpathFile = Join-Path $benchDir "target\classpath.txt"
$outFile = Join-Path $benchDir "target\ollama-hybrid-results.json"

if (-not (Test-Path $dataDir)) {
    Write-Host "Dataset folder not found: $dataDir" -ForegroundColor Yellow
    Write-Host "Download CORD-v2 and SROIE first:"
    Write-Host "  uv run --with datasets --with pillow python benchmark/fetch_datasets.py"
    exit 1
}

if ([string]::IsNullOrWhiteSpace($OllamaUrl)) {
    Write-Host "Usage examples:" -ForegroundColor Cyan
    Write-Host "  1) List models on your Ollama server:"
    Write-Host "     .\benchmark\run-ollama-hybrid.ps1 -OllamaUrl http://<server-ip>:11434 -ListModels"
    Write-Host "  2) Run hybrid vision benchmark (20 SROIE receipts):"
    Write-Host "     .\benchmark\run-ollama-hybrid.ps1 -OllamaUrl http://<server-ip>:11434 -Model qwen2.5vl -Dataset sroie -Limit 20"
    Write-Host "  3) Run full split across both datasets:"
    Write-Host "     .\benchmark\run-ollama-hybrid.ps1 -OllamaUrl http://<server-ip>:11434 -Model qwen2.5vl -Dataset all -Limit 100"
    Write-Host "  4) Text-only mode (for non-vision models, sends OCR text only):"
    Write-Host "     .\benchmark\run-ollama-hybrid.ps1 -OllamaUrl http://<server-ip>:11434 -Model llama3.2 -Dataset sroie -Limit 20 -TextOnly"
    exit 1
}

if ($Rebuild -or -not (Test-Path $classesDir) -or -not (Test-Path $classpathFile)) {
    Write-Host "Compiling benchmark module..." -ForegroundColor Cyan
    mvn -q -f (Join-Path $benchDir "pom.xml") compile dependency:build-classpath "-Dmdep.outputFile=target/classpath.txt"
    if ($LASTEXITCODE -ne 0) {
        Write-Host "Maven build failed (exit code $LASTEXITCODE)." -ForegroundColor Red
        exit $LASTEXITCODE
    }
}

$depsCp = (Get-Content $classpathFile -Raw).Trim()
$cp = "$classesDir;$depsCp"

if ($ListModels -or [string]::IsNullOrWhiteSpace($Model)) {
    java --enable-native-access=ALL-UNNAMED -cp $cp io.joshuasalcedo.valueobject.benchmark.OllamaHybridBenchmark --url $OllamaUrl --list-models --timeout $TimeoutSec
    $code = $LASTEXITCODE
    if ($code -ne 0) { exit $code }
    if (-not $ListModels -and [string]::IsNullOrWhiteSpace($Model)) {
        Write-Host ""
        Write-Host "No -Model specified. Re-run with one of the models above, for example:" -ForegroundColor Yellow
        Write-Host "  .\benchmark\run-ollama-hybrid.ps1 -OllamaUrl $OllamaUrl -Model <model-name> -Dataset $Dataset -Limit $Limit"
    }
    exit 0
}

$javaArgs = @(
    "--enable-native-access=ALL-UNNAMED",
    "-cp", $cp,
    "io.joshuasalcedo.valueobject.benchmark.OllamaHybridBenchmark",
    "--url", $OllamaUrl,
    "--model", $Model,
    "--dataset", $Dataset,
    "--limit", "$Limit",
    "--mode", $Mode,
    "--timeout", "$TimeoutSec",
    "--data", $dataDir,
    "--out", $outFile
)
if ($TextOnly) {
    $javaArgs += "--text-only"
}

& java @javaArgs
exit $LASTEXITCODE
