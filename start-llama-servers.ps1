<#
.SYNOPSIS
    Starts (and optionally downloads/sets up) dual llama.cpp servers for Option B:
      - Port 8081: GPU Vision + Chat (gemma-4-E2B-it Q4_K_M + mmproj-F16, flash-attn + q8_0 KV cache)
      - Port 8082: CPU Embeddings (nomic-embed-text-v1.5 Q8_0, -ngl 0 --embedding --pooling mean)
.DESCRIPTION
    Compatible with Windows PowerShell 5.1 and PowerShell 7+.
#>

[CmdletBinding()]
param(
    [switch]$Stop,
    [switch]$SkipDownload,
    [int]$ChatPort = 8081,
    [int]$EmbedPort = 8082
)

$ErrorActionPreference = "Stop"

try {
    [Console]::OutputEncoding = [System.Text.Encoding]::UTF8
    $OutputEncoding = [System.Text.Encoding]::UTF8
} catch {}

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$AppDir = $ScriptDir
if (-not (Test-Path (Join-Path $AppDir "pom.xml"))) {
    $AppDir = "C:\Dev\glasgow-property-ai-agent"
}

$BinDir = Join-Path $AppDir "tools\llama-cpp"
$ModelDir = Join-Path $AppDir "models"
$LogDir = Join-Path $AppDir "logs"

function Find-LlamaServerExe {
    if (-not (Test-Path $BinDir)) { return $null }
    $direct = Join-Path $BinDir "llama-server.exe"
    if (Test-Path $direct) { return $direct }
    $found = Get-ChildItem -Path $BinDir -Filter "llama-server.exe" -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($found) { return $found.FullName }
    return $null
}

function Test-ServerHealth {
    param([int]$Port)
    try {
        $resp = Invoke-WebRequest -Uri "http://127.0.0.1:$Port/health" -Method Get -TimeoutSec 2 -UseBasicParsing -ErrorAction Stop
        return ($resp.StatusCode -eq 200)
    } catch {
        return $false
    }
}

function Download-File {
    param([string]$Url, [string]$OutFile, [string]$Label)
    $parent = Split-Path -Parent $OutFile
    if (-not (Test-Path $parent)) {
        New-Item -ItemType Directory -Path $parent -Force | Out-Null
    }
    Write-Host "[+] Downloading $Label..." -ForegroundColor Cyan
    Write-Host "    URL: $Url" -ForegroundColor DarkGray
    $curlCmd = Get-Command "curl.exe" -ErrorAction SilentlyContinue
    if ($curlCmd) {
        & $curlCmd.Source -L --fail --retry 3 --continue-at - -o $OutFile $Url
        if ($LASTEXITCODE -eq 0 -and (Test-Path $OutFile)) {
            return
        }
        Write-Host "[!] curl.exe returned $LASTEXITCODE; retrying with Invoke-WebRequest..." -ForegroundColor Yellow
    }
    $prevProgress = $ProgressPreference
    $ProgressPreference = 'SilentlyContinue'
    try {
        Invoke-WebRequest -Uri $Url -OutFile $OutFile -UseBasicParsing
    } finally {
        $ProgressPreference = $prevProgress
    }
}

if ($Stop) {
    Write-Host "[+] Stopping llama-server processes on ports $ChatPort / $EmbedPort..." -ForegroundColor Cyan
    try {
        $procs = Get-CimInstance Win32_Process -Filter "Name = 'llama-server.exe'" -ErrorAction SilentlyContinue
        foreach ($p in $procs) {
            if ($p.CommandLine -match "--port\s+$ChatPort\b" -or $p.CommandLine -match "--port\s+$EmbedPort\b") {
                Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
                Write-Host "[OK] Stopped PID $($p.ProcessId)" -ForegroundColor Green
            }
        }
    } catch {
        Get-Process -Name "llama-server" -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
        Write-Host "[OK] Stopped llama-server processes." -ForegroundColor Green
    }
    exit 0
}

$llamaExe = Find-LlamaServerExe
if (-not $llamaExe) {
    if ($SkipDownload) {
        Write-Error "llama-server.exe was not found under $BinDir (and -SkipDownload was set)."
        exit 1
    }
    Write-Host "[+] Fetching latest llama.cpp Windows CUDA 12.4 release metadata from GitHub..." -ForegroundColor Cyan
    $releases = Invoke-RestMethod -Uri "https://api.github.com/repos/ggml-org/llama.cpp/releases?per_page=10" `
        -Headers @{ "User-Agent" = "glasgow-property-ai-agent" } -TimeoutSec 20

    $llamaAsset = $null
    $cudartAsset = $null
    foreach ($rel in $releases) {
        $a1 = $rel.assets | Where-Object { $_.name -match "^llama-.*-bin-win-cuda-12\.4-x64\.zip$" } | Select-Object -First 1
        $a2 = $rel.assets | Where-Object { $_.name -match "^cudart-llama-bin-win-cuda-12\.4-x64\.zip$" } | Select-Object -First 1
        if ($a1 -and $a2) {
            $llamaAsset = $a1
            $cudartAsset = $a2
            Write-Host "[OK] Found release $($rel.tag_name): $($a1.name) + $($a2.name)" -ForegroundColor Green
            break
        }
    }
    if (-not $llamaAsset -or -not $cudartAsset) {
        Write-Error "Could not find Windows CUDA 12.4 release assets on ggml-org/llama.cpp."
        exit 1
    }

    if (-not (Test-Path $BinDir)) {
        New-Item -ItemType Directory -Path $BinDir -Force | Out-Null
    }
    $zipLlama = Join-Path $BinDir $llamaAsset.name
    $zipCudart = Join-Path $BinDir $cudartAsset.name

    Download-File -Url $llamaAsset.browser_download_url -OutFile $zipLlama -Label $llamaAsset.name
    Download-File -Url $cudartAsset.browser_download_url -OutFile $zipCudart -Label $cudartAsset.name

    Write-Host "[+] Extracting llama.cpp binaries..." -ForegroundColor Cyan
    Expand-Archive -Path $zipLlama -DestinationPath $BinDir -Force
    $llamaExe = Find-LlamaServerExe
    if (-not $llamaExe) {
        Write-Error "Extracted archive did not contain llama-server.exe under $BinDir."
        exit 1
    }
    $exeDir = Split-Path -Parent $llamaExe
    Expand-Archive -Path $zipCudart -DestinationPath $exeDir -Force
    Remove-Item $zipLlama, $zipCudart -Force -ErrorAction SilentlyContinue
    Write-Host "[OK] Installed llama-server.exe at $llamaExe" -ForegroundColor Green
}

$GemmaModel = Join-Path $ModelDir "gemma-4-E2B-it-Q4_K_M.gguf"
$GemmaMmproj = Join-Path $ModelDir "mmproj-F16.gguf"
$NomicModel = Join-Path $ModelDir "nomic-embed-text-v1.5.Q8_0.gguf"

if (-not $SkipDownload) {
    if (-not (Test-Path $ModelDir)) {
        New-Item -ItemType Directory -Path $ModelDir -Force | Out-Null
    }
    if (-not (Test-Path $GemmaModel)) {
        Download-File -Url "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_K_M.gguf" `
            -OutFile $GemmaModel -Label "gemma-4-E2B-it-Q4_K_M.gguf"
    }
    if (-not (Test-Path $GemmaMmproj)) {
        Download-File -Url "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/main/mmproj-F16.gguf" `
            -OutFile $GemmaMmproj -Label "mmproj-F16.gguf (Gemma 4 vision projector)"
    }
    if (-not (Test-Path $NomicModel)) {
        Download-File -Url "https://huggingface.co/nomic-ai/nomic-embed-text-v1.5-GGUF/resolve/main/nomic-embed-text-v1.5.Q8_0.gguf" `
            -OutFile $NomicModel -Label "nomic-embed-text-v1.5.Q8_0.gguf"
    }
}

foreach ($reqFile in @($GemmaModel, $GemmaMmproj, $NomicModel)) {
    if (-not (Test-Path $reqFile)) {
        Write-Error "Required model file missing: $reqFile"
        exit 1
    }
}

if (-not (Test-Path $LogDir)) {
    New-Item -ItemType Directory -Path $LogDir -Force | Out-Null
}
$exeWorkDir = Split-Path -Parent $llamaExe

if (Test-ServerHealth -Port $ChatPort) {
    Write-Host "[OK] GPU Chat/Vision llama-server is already healthy on http://127.0.0.1:$ChatPort" -ForegroundColor Green
} else {
    Write-Host "[+] Starting GPU Vision + Chat llama-server on http://127.0.0.1:$ChatPort..." -ForegroundColor Cyan
    $chatOut = Join-Path $LogDir "llama-chat-stdout.log"
    $chatErr = Join-Path $LogDir "llama-chat-stderr.log"
    $chatArgs = @(
        "-m", "`"$GemmaModel`"",
        "--mmproj", "`"$GemmaMmproj`"",
        "--alias", "gemma4:e2b",
        "--host", "127.0.0.1",
        "--port", "$ChatPort",
        "-ngl", "99",
        "-c", "8192",
        "--flash-attn", "on",
        "--cache-type-k", "q8_0",
        "--cache-type-v", "q8_0",
        "--jinja",
        "--parallel", "1"
    )
    Start-Process -FilePath $llamaExe -ArgumentList $chatArgs -WorkingDirectory $exeWorkDir `
        -WindowStyle Hidden -RedirectStandardOutput $chatOut -RedirectStandardError $chatErr | Out-Null
}

if (Test-ServerHealth -Port $EmbedPort) {
    Write-Host "[OK] CPU Embedding llama-server is already healthy on http://127.0.0.1:$EmbedPort" -ForegroundColor Green
} else {
    Write-Host "[+] Starting CPU Embedding llama-server on http://127.0.0.1:$EmbedPort..." -ForegroundColor Cyan
    $embedOut = Join-Path $LogDir "llama-embed-stdout.log"
    $embedErr = Join-Path $LogDir "llama-embed-stderr.log"
    $embedArgs = @(
        "-m", "`"$NomicModel`"",
        "--alias", "nomic-embed-text",
        "--host", "127.0.0.1",
        "--port", "$EmbedPort",
        "-ngl", "0",
        "-c", "2048",
        "--batch-size", "2048",
        "--ubatch-size", "2048",
        "--embedding",
        "--pooling", "mean"
    )
    Start-Process -FilePath $llamaExe -ArgumentList $embedArgs -WorkingDirectory $exeWorkDir `
        -WindowStyle Hidden -RedirectStandardOutput $embedOut -RedirectStandardError $embedErr | Out-Null
}

Write-Host "[+] Waiting for llama-server /health checks..." -ForegroundColor Cyan
$chatReady = $false
$embedReady = $false
for ($i = 0; $i -lt 60; $i++) {
    if (-not $chatReady) { $chatReady = Test-ServerHealth -Port $ChatPort }
    if (-not $embedReady) { $embedReady = Test-ServerHealth -Port $EmbedPort }
    if ($chatReady -and $embedReady) { break }
    Start-Sleep -Seconds 1
}

if ($chatReady) {
    Write-Host "[OK] GPU Chat/Vision ready at http://127.0.0.1:$ChatPort (gemma4:e2b)" -ForegroundColor Green
} else {
    Write-Host "[!] Chat/Vision llama-server did not pass /health within 60s. Check $LogDir\llama-chat-stderr.log" -ForegroundColor Yellow
}

if ($embedReady) {
    Write-Host "[OK] CPU Embedding ready at http://127.0.0.1:$EmbedPort (nomic-embed-text)" -ForegroundColor Green
} else {
    Write-Host "[!] Embedding llama-server did not pass /health within 60s. Check $LogDir\llama-embed-stderr.log" -ForegroundColor Yellow
}
