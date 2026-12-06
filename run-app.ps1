<#
.SYNOPSIS
    Launcher script for Glasgow Property AI Agent.
.DESCRIPTION
    Compatible with Windows PowerShell 5.1 and PowerShell 7+.
    Checks prerequisites (Java, Maven, Docker, Ollama), starts the database and Ollama if needed,
    launches Spring Boot via Maven, waits for Tomcat to become healthy, and opens the browser.
#>

[CmdletBinding()]
param(
    [switch]$NoBrowser,
    [switch]$SkipPrereqCheck,
    [switch]$Clean
)

# Use Continue so native command stderr (like Java or Docker diagnostics) does not abort the script
$ErrorActionPreference = "Continue"

# Enable native access for Java 21+ / Java 25 to silence restricted method warnings
if ([string]::IsNullOrWhiteSpace($env:MAVEN_OPTS)) {
    $env:MAVEN_OPTS = "--enable-native-access=ALL-UNNAMED"
} elseif ($env:MAVEN_OPTS -notmatch "--enable-native-access=") {
    $env:MAVEN_OPTS = "$($env:MAVEN_OPTS) --enable-native-access=ALL-UNNAMED"
}

# Force UTF-8 output where supported
try {
    [Console]::OutputEncoding = [System.Text.Encoding]::UTF8
    $OutputEncoding = [System.Text.Encoding]::UTF8
} catch {}

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$AppDir = $ScriptDir
if (-not (Test-Path (Join-Path $AppDir "pom.xml"))) {
    $AppDir = "C:\Dev\glasgow-property-ai-agent"
}
if (-not (Test-Path $AppDir)) {
    $AppDir = $ScriptDir
}
Set-Location $AppDir

if ($Clean) {
    Write-Host "[+] Cleaning target directory..." -ForegroundColor Cyan
    if (Test-Path "$AppDir\target") {
        try {
            & attrib -r /s "$AppDir\target\*" 2>$null
            Remove-Item -Path "$AppDir\target" -Recurse -Force -ErrorAction SilentlyContinue
            Write-Host "[OK] Cleaned target directory." -ForegroundColor Green
        } catch {
            Write-Host "[!] Could not completely remove target: $_" -ForegroundColor Yellow
        }
    }
}

function Write-Step {
    param([string]$Text)
    Write-Host ""
    Write-Host "[+] $Text" -ForegroundColor Cyan
}

function Write-Success {
    param([string]$Text)
    Write-Host "[OK] $Text" -ForegroundColor Green
}

function Write-WarnMsg {
    param([string]$Text)
    Write-Host "[!] $Text" -ForegroundColor Yellow
}

function Write-ErrMsg {
    param([string]$Text)
    Write-Host "[X] $Text" -ForegroundColor Red
}

function Find-CommandPath {
    param([string]$CmdName)
    $cmd = Get-Command $CmdName -ErrorAction SilentlyContinue
    if ($cmd) {
        if ($cmd.Source) { return $cmd.Source }
        if ($cmd.Path) { return $cmd.Path }
        return $cmd.Name
    }
    return $null
}

function Get-LocalPhoneUrls {
    $lanUrls = New-Object System.Collections.Generic.List[string]
    $tailscaleUrls = New-Object System.Collections.Generic.List[string]
    try {
        $interfaces = [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()
        foreach ($nic in $interfaces) {
            if ($nic.OperationalStatus -ne [System.Net.NetworkInformation.OperationalStatus]::Up) {
                continue
            }
            $typeName = $nic.NetworkInterfaceType.ToString()
            if ($typeName -eq 'Loopback' -or $typeName -eq 'Tunnel') {
                continue
            }
            $label = "$($nic.Name) $($nic.Description)"
            $isTailscaleNic = $label -match 'Tailscale'
            if (-not $isTailscaleNic -and ($label -match 'WSL|vEthernet|Hyper-V|Docker|VMware|VirtualBox|Virtual')) {
                continue
            }
            $props = $nic.GetIPProperties()
            foreach ($uni in $props.UnicastAddresses) {
                if ($uni.Address.AddressFamily -ne [System.Net.Sockets.AddressFamily]::InterNetwork) {
                    continue
                }
                $ip = $uni.Address.IPAddressToString
                $parts = $ip.Split('.')
                if ($parts.Length -ne 4) { continue }
                $a = [int]$parts[0]
                $b = [int]$parts[1]
                $url = "http://${ip}:8080"
                if ($a -eq 100 -and $b -ge 64 -and $b -le 127) {
                    if (-not $tailscaleUrls.Contains($url)) {
                        $tailscaleUrls.Add($url)
                    }
                } elseif (($a -eq 192 -and $b -eq 168) -or $a -eq 10 -or ($a -eq 172 -and $b -ge 16 -and $b -le 31)) {
                    if (-not $lanUrls.Contains($url)) {
                        $lanUrls.Add($url)
                    }
                }
            }
        }
    } catch {}
    return [PSCustomObject]@{
        LanUrls = $lanUrls
        TailscaleUrls = $tailscaleUrls
    }
}

function Write-PhoneAccessBanner {
    $urls = Get-LocalPhoneUrls
    Write-Host ""
    Write-Host "---------------- Phone & Desktop Access ----------------" -ForegroundColor Cyan
    Write-Host "  Desktop:          http://localhost:8080" -ForegroundColor White
    if ($urls.LanUrls.Count -gt 0) {
        foreach ($u in $urls.LanUrls) {
            Write-Host "  Phone (Wi-Fi):    $u" -ForegroundColor Green
        }
    } else {
        Write-Host "  Phone (Wi-Fi):    No active private Wi-Fi/LAN IPv4 detected" -ForegroundColor Yellow
    }
    if ($urls.TailscaleUrls.Count -gt 0) {
        foreach ($u in $urls.TailscaleUrls) {
            Write-Host "  Phone (Tailscale): $u" -ForegroundColor Green
        }
    }
    Write-Host "  Tip: If your phone cannot connect, run .\enable-phone-access.ps1 once as Administrator." -ForegroundColor DarkGray
    Write-Host "--------------------------------------------------------" -ForegroundColor Cyan
}

Clear-Host
Write-Host "==========================================================" -ForegroundColor Magenta
Write-Host "       Glasgow Property AI Agent Launcher" -ForegroundColor White
Write-Host "       Strathclyde Commuter & Family Layout Engine" -ForegroundColor Gray
Write-Host "==========================================================" -ForegroundColor Magenta
Write-Host "Working Directory: $AppDir" -ForegroundColor DarkGray

# 1. Check Java
Write-Step "Checking Java environment..."
$javaBin = Find-CommandPath "java"
if (-not $javaBin) {
    Write-ErrMsg "Java was not found in PATH! Please install Java 21+ or ensure it is in PATH."
    Read-Host "Press Enter to exit..."
    exit 1
}
$javaVer = try { (& java --version | Select-Object -First 1) } catch { "Java detected" }
Write-Success "Java detected: $javaVer"

# 2. Check Maven
Write-Step "Checking Maven..."
$mvnCmd = Find-CommandPath "mvn.cmd"
if (-not $mvnCmd) {
    $mvnCmd = Find-CommandPath "mvn"
}
if (-not $mvnCmd -and (Test-Path "C:\Users\jebil\.m2\apache-maven-3.9.9\bin\mvn.cmd")) {
    $mvnCmd = "C:\Users\jebil\.m2\apache-maven-3.9.9\bin\mvn.cmd"
}
if (-not $mvnCmd) {
    Write-ErrMsg "Maven ('mvn') was not found! Please ensure Maven 3.9+ is installed or in PATH."
    Read-Host "Press Enter to exit..."
    exit 1
}
Write-Success "Using Maven: $mvnCmd"

# 3. Check Docker & PostgreSQL
Write-Step "Checking Docker & PostgreSQL (pgvector)..."
$dockerCmd = Find-CommandPath "docker"
if ($dockerCmd) {
    try {
        $dockerPing = & docker info 2>$null
        if ($LASTEXITCODE -eq 0) {
            Write-Success "Docker engine is running."
            # Ensure container is up
            $pgRunning = & docker ps --filter "name=glasgow-property-postgres" --filter "status=running" -q
            if (-not $pgRunning) {
                Write-Host "  Starting Postgres pgvector container via docker compose..." -ForegroundColor DarkGray
                & docker compose -f "$AppDir\compose.yaml" up -d
                if ($LASTEXITCODE -ne 0) {
                    Write-WarnMsg "docker compose exited with code $LASTEXITCODE."
                } else {
                    Start-Sleep -Seconds 2
                    Write-Success "PostgreSQL container is up and running."
                }
            } else {
                Write-Success "PostgreSQL container is up and running."
            }
        } else {
            Write-WarnMsg "Docker engine is not responding. Ensure Docker Desktop is started."
        }
    } catch {
        Write-WarnMsg "Docker check skipped: $_"
    }
} else {
    Write-WarnMsg "Docker CLI not found in PATH; Spring Boot docker compose starter will attempt to manage it."
}

# 4. Check AI LLM Runtime (llama.cpp servers or Ollama)
$useLlamaCppChat = $false
if (-not [string]::IsNullOrWhiteSpace($env:AI_CHAT_PROVIDER)) {
    $useLlamaCppChat = ($env:AI_CHAT_PROVIDER.Trim().ToLower() -match "^(llamacpp|llama\.cpp|llama-server|openai)$")
} elseif (Test-Path "$AppDir\src\main\resources\application.yml") {
    $ymlLines = Get-Content "$AppDir\src\main\resources\application.yml" -ErrorAction SilentlyContinue
    $chatLine = ($ymlLines | Where-Object { $_ -match "^\s*chat-provider:" } | Select-Object -First 1)
    if ($chatLine -and ($chatLine -match ":\s*(\$\{[^:]+:)?(llamacpp|llama\.cpp|llama-server|openai)")) {
        $useLlamaCppChat = $true
    }
}

if ($useLlamaCppChat) {
    Write-Step "Checking llama.cpp dual servers (GPU :8081 + CPU Embeddings :8082)..."
    $chatOk = $false
    $embedOk = $false
    try {
        $r1 = Invoke-WebRequest -Uri "http://127.0.0.1:8081/health" -Method Get -TimeoutSec 2 -UseBasicParsing -ErrorAction SilentlyContinue
        if ($r1 -and $r1.StatusCode -eq 200) { $chatOk = $true }
    } catch {}
    try {
        $r2 = Invoke-WebRequest -Uri "http://127.0.0.1:8082/health" -Method Get -TimeoutSec 2 -UseBasicParsing -ErrorAction SilentlyContinue
        if ($r2 -and $r2.StatusCode -eq 200) { $embedOk = $true }
    } catch {}

    if ($chatOk -and $embedOk) {
        Write-Success "llama.cpp GPU Vision/Chat (:8081) and CPU Embedding (:8082) servers are online."
    } else {
        $llamaStartScript = Join-Path $AppDir "start-llama-servers.ps1"
        $hasLlamaBin = (Get-ChildItem -Path (Join-Path $AppDir "tools\llama-cpp") -Filter "llama-server.exe" -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1)
        $hasGemmaGguf = Test-Path (Join-Path $AppDir "models\gemma-4-E2B-it-Q4_K_M.gguf")
        if ((Test-Path $llamaStartScript) -and $hasLlamaBin -and $hasGemmaGguf) {
            Write-Host "  Starting local llama.cpp dual servers via start-llama-servers.ps1 -SkipDownload..." -ForegroundColor DarkGray
            & $llamaStartScript -SkipDownload
        } else {
            Write-WarnMsg "llama.cpp servers are offline (and local GGUF binaries/models were not found yet)."
            Write-WarnMsg "Run '.\start-llama-servers.ps1' once to download llama-server + GGUF models, or set AI_CHAT_PROVIDER=ollama."
        }
    }
} else {
    Write-Step "Checking Ollama LLM service..."
    $ollamaRunning = $false
    try {
        $ollamaCheck = Invoke-RestMethod -Uri "http://127.0.0.1:11434/api/tags" -Method Get -TimeoutSec 2 -ErrorAction SilentlyContinue
        if ($ollamaCheck) {
            $ollamaRunning = $true
            Write-Success "Ollama service is online on http://127.0.0.1:11434"
            $models = @($ollamaCheck.models | ForEach-Object { $_.name })
            $hasVisionOrGemma = $models | Where-Object { $_ -match "gemma4" -or $_ -match "vision" -or $_ -match "llama3" }
            $hasEmbed = $models | Where-Object { $_ -match "nomic-embed" -or $_ -match "embed" }
            if ($hasVisionOrGemma) {
                Write-Host "  Found vision/ranking model: $($hasVisionOrGemma -join ', ')" -ForegroundColor DarkGray
            } else {
                Write-WarnMsg "Recommended model 'gemma4:e4b' or 'llama3.2-vision' not detected. Ollama will fall back to heuristic extraction."
            }
            if ($hasEmbed) {
                Write-Host "  Found embedding model: $($hasEmbed -join ', ')" -ForegroundColor DarkGray
            } else {
                Write-WarnMsg "Recommended embedding model 'nomic-embed-text' not found. Vector search requires 'ollama pull nomic-embed-text'."
            }
        }
    } catch {
        Write-WarnMsg "Ollama is not running on http://127.0.0.1:11434."
        $ollamaBin = Find-CommandPath "ollama"
        if (-not $ollamaBin -and (Test-Path "$env:LOCALAPPDATA\Programs\Ollama\ollama.exe")) {
            $ollamaBin = "$env:LOCALAPPDATA\Programs\Ollama\ollama.exe"
        }
        if ($ollamaBin) {
            Write-Host "  Attempting to start Ollama in background ($ollamaBin serve)..." -ForegroundColor DarkGray
            Start-Process -FilePath $ollamaBin -ArgumentList "serve" -WindowStyle Hidden
            Start-Sleep -Seconds 3
        } else {
            Write-WarnMsg "Could not auto-start Ollama. The app will use deterministic heuristic scoring."
        }
    }
}

# 5. Check if port 8080 is already in use
Write-Step "Checking port 8080..."
$portInUse = Get-NetTCPConnection -LocalPort 8080 -State Listen -ErrorAction SilentlyContinue
if ($portInUse) {
    $existingPid = $portInUse.OwningProcess | Select-Object -First 1
    $procObj = Get-Process -Id $existingPid -ErrorAction SilentlyContinue
    $procName = if ($procObj) { $procObj.ProcessName } else { "Unknown" }
    Write-WarnMsg "Port 8080 is currently in use by process $existingPid ($procName)."
    
    # Check if app is already responding
    try {
        $testReq = Invoke-RestMethod -Uri "http://127.0.0.1:8080/api/properties/scrape-status" -TimeoutSec 2 -ErrorAction SilentlyContinue
        if ($testReq) {
            Write-Success "Glasgow Property AI Agent is ALREADY running on http://localhost:8080!"
            Write-PhoneAccessBanner
            if (-not $NoBrowser) {
                Write-Host "Opening browser..." -ForegroundColor Cyan
                Start-Process "http://localhost:8080"
            }
            Write-Host "`nApp is already active." -ForegroundColor Green
            Read-Host "Press Enter to exit this launcher..."
            exit 0
        }
    } catch {}

    if ($existingPid -and $existingPid -gt 4) {
        $answer = Read-Host "Kill process $existingPid ($procName) to restart fresh? (Y/N)"
        if ($answer -match "^[Yy]") {
            Stop-Process -Id $existingPid -Force -ErrorAction SilentlyContinue
            Start-Sleep -Seconds 1
            Write-Success "Process $existingPid terminated."
        } else {
            Write-WarnMsg "Continuing without terminating existing process on port 8080."
        }
    } else {
        Write-WarnMsg "System process ($existingPid) holds port 8080; cannot terminate automatically."
    }
}

# Ensure target files don't have stale Windows ReadOnly flags that block Maven resources
if (Test-Path "$AppDir\target") {
    try {
        & attrib -r /s "$AppDir\target\*" 2>$null
    } catch {}
}

# 6. Launch Spring Boot application
Write-Step "Launching Glasgow Property AI Agent via Spring Boot..."
Write-PhoneAccessBanner
Write-Host "Running: $mvnCmd spring-boot:run" -ForegroundColor DarkGray
Write-Host "Please wait while Spring Boot initializes Tomcat, JPA, and pre-warms local LLM models...`n" -ForegroundColor DarkGray

$browserJob = $null
if (-not $NoBrowser) {
    # Background monitor to open the browser as soon as the server is ready
    $browserJob = Start-Job -ScriptBlock {
        param($AppUrl)
        for ($i = 0; $i -lt 90; $i++) {
            Start-Sleep -Seconds 1
            try {
                $req = [System.Net.WebRequest]::Create("$AppUrl/api/properties/scrape-status")
                $req.Timeout = 1500
                $resp = $req.GetResponse()
                if ($resp) {
                    $code = [int]$resp.StatusCode
                    $resp.Close()
                    if ($code -eq 200) {
                        Start-Process $AppUrl
                        break
                    }
                }
            } catch {}
        }
    } -ArgumentList "http://localhost:8080"
}

# Run Maven Spring Boot (keeps console attached for real-time output)
try {
    & $mvnCmd spring-boot:run
} catch {
    Write-ErrMsg "Application execution failed: $_"
} finally {
    if ($browserJob) {
        Stop-Job $browserJob -ErrorAction SilentlyContinue
        Remove-Job $browserJob -Force -ErrorAction SilentlyContinue
    }
    Write-Host "`nGlasgow Property AI Agent session closed." -ForegroundColor Gray
    Read-Host "Press Enter to exit..."
}
