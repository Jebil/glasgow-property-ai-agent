<#
.SYNOPSIS
    Enables Windows Defender Firewall inbound access on TCP port 8080 for Private networks (Home Wi-Fi).
.DESCRIPTION
    Compatible with Windows PowerShell 5.1 and PowerShell 7+.
    Creates or updates a Private-profile-only inbound rule so phones on the same home Wi-Fi
    can open the Glasgow Property AI Agent without exposing Public networks.
#>

$ErrorActionPreference = "Stop"

$currentPrincipal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
$isAdmin = $currentPrincipal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)

if (-not $isAdmin) {
    Write-Host ""
    Write-Host "[!] Administrator privileges are required to add the Windows Firewall rule." -ForegroundColor Yellow
    Write-Host "    You can either:" -ForegroundColor Gray
    Write-Host "      1) Right-click PowerShell -> 'Run as administrator' and run:" -ForegroundColor Gray
    Write-Host "         .\enable-phone-access.ps1" -ForegroundColor White
    $choice = Read-Host "    Or press Y now to relaunch elevated as Administrator (Y/N)"
    if ($choice -match "^[Yy]") {
        $scriptPath = $MyInvocation.MyCommand.Path
        $psExe = (Get-Process -Id $PID -ErrorAction SilentlyContinue).Path
        if ([string]::IsNullOrWhiteSpace($psExe)) {
            $psExe = "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe"
        }
        Start-Process -FilePath $psExe -ArgumentList "-NoLogo -NoProfile -ExecutionPolicy Bypass -File `"$scriptPath`"" -Verb RunAs
        exit 0
    }
    exit 1
}

$ruleName = "Glasgow Property AI Agent (LAN 8080)"
Write-Host ""
Write-Host "[+] Checking Windows network profile (Wi-Fi / Ethernet)..." -ForegroundColor Cyan

try {
    $profiles = @(Get-NetConnectionProfile -ErrorAction SilentlyContinue | Where-Object {
        $_.InterfaceAlias -notmatch 'WSL|vEthernet|Hyper-V|Docker|Loopback'
    })
    foreach ($netProfile in $profiles) {
        if ($netProfile.NetworkCategory -eq 'Public') {
            Write-Host "[!] Network '$($netProfile.Name)' ($($netProfile.InterfaceAlias)) is currently set to 'Public'." -ForegroundColor Yellow
            Write-Host "    Windows Firewall blocks inbound phone connections on Public networks even after adding a Private rule." -ForegroundColor Gray
            $switchChoice = Read-Host "    Switch '$($netProfile.Name)' ($($netProfile.InterfaceAlias)) from Public to Private so your phone can connect on home Wi-Fi? (Y/N)"
            if ($switchChoice -match "^[Yy]") {
                Set-NetConnectionProfile -InterfaceIndex $netProfile.InterfaceIndex -NetworkCategory Private
                Write-Host "[OK] Switched '$($netProfile.Name)' ($($netProfile.InterfaceAlias)) to Private." -ForegroundColor Green
            } else {
                Write-Host "[!] Left '$($netProfile.Name)' as Public; phone access on Wi-Fi will stay blocked until it is Private." -ForegroundColor Yellow
            }
        } else {
            Write-Host "[OK] Network '$($netProfile.Name)' ($($netProfile.InterfaceAlias)) is $($netProfile.NetworkCategory)." -ForegroundColor Green
        }
    }
} catch {
    Write-Host "[!] Could not inspect network profiles automatically: $_" -ForegroundColor Yellow
}

Write-Host ""
Write-Host "[+] Configuring Windows Firewall rule '$ruleName' (Private profile, LocalSubnet, TCP 8080)..." -ForegroundColor Cyan

$existing = Get-NetFirewallRule -DisplayName $ruleName -ErrorAction SilentlyContinue
if ($existing) {
    Remove-NetFirewallRule -DisplayName $ruleName
}

New-NetFirewallRule `
    -DisplayName $ruleName `
    -Direction Inbound `
    -Action Allow `
    -Protocol TCP `
    -LocalPort 8080 `
    -Profile Private `
    -RemoteAddress LocalSubnet `
    -Enabled True `
    -Description "Allows devices on your trusted Private Wi-Fi/LAN subnet to access Glasgow Property AI Agent on port 8080." | Out-Null

Write-Host "[OK] Firewall rule created: '$ruleName' (Private / LocalSubnet / TCP 8080)." -ForegroundColor Green

try {
    Write-Host ""
    Write-Host "Verified Network Profiles:" -ForegroundColor Cyan
    Get-NetConnectionProfile -ErrorAction SilentlyContinue | Where-Object {
        $_.InterfaceAlias -notmatch 'WSL|vEthernet|Hyper-V|Docker|Loopback'
    } | ForEach-Object {
        Write-Host ("  - {0} ({1}): {2}" -f $_.Name, $_.InterfaceAlias, $_.NetworkCategory) -ForegroundColor White
    }
} catch {}

$lanIps = New-Object System.Collections.Generic.List[string]
try {
    $interfaces = [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()
    foreach ($nic in $interfaces) {
        if ($nic.OperationalStatus -ne [System.Net.NetworkInformation.OperationalStatus]::Up) { continue }
        $typeName = $nic.NetworkInterfaceType.ToString()
        if ($typeName -eq 'Loopback' -or $typeName -eq 'Tunnel') { continue }
        $label = "$($nic.Name) $($nic.Description)"
        if ($label -match 'WSL|vEthernet|Hyper-V|Docker|VMware|VirtualBox|Virtual') { continue }
        foreach ($uni in $nic.GetIPProperties().UnicastAddresses) {
            if ($uni.Address.AddressFamily -ne [System.Net.Sockets.AddressFamily]::InterNetwork) { continue }
            $ip = $uni.Address.IPAddressToString
            $parts = $ip.Split('.')
            if ($parts.Length -ne 4) { continue }
            $a = [int]$parts[0]
            $b = [int]$parts[1]
            if (($a -eq 192 -and $b -eq 168) -or $a -eq 10 -or ($a -eq 172 -and $b -ge 16 -and $b -le 31)) {
                if (-not $lanIps.Contains($ip)) { $lanIps.Add($ip) }
            }
        }
    }
} catch {}

Write-Host ""
Write-Host "Phone Access URL (on the same Wi-Fi):" -ForegroundColor Cyan
if ($lanIps.Count -gt 0) {
    foreach ($ip in $lanIps) {
        Write-Host "  http://${ip}:8080" -ForegroundColor Green
    }
} else {
    Write-Host "  http://<YOUR-PC-WIFI-IP>:8080" -ForegroundColor Yellow
}

Write-Host ""
Write-Host "Checklist if your phone still cannot connect:" -ForegroundColor Cyan
Write-Host "  - Make sure your phone is on the same main home Wi-Fi (not Guest Wi-Fi or cellular/VPN)." -ForegroundColor Gray
Write-Host "  - Make sure the app is running (via .\run-app.ps1)." -ForegroundColor Gray
Write-Host ""
Write-Host "Want access away from home (4G/5G) later?" -ForegroundColor Cyan
Write-Host "  1. Install Tailscale on this PC and on your phone (https://tailscale.com/download)." -ForegroundColor Gray
Write-Host "  2. Sign into the same Tailscale account on both devices." -ForegroundColor Gray
Write-Host "  3. Open http://<your-pc-tailscale-ip>:8080 on your phone (already permitted by the app)." -ForegroundColor Gray
Write-Host ""
Read-Host "Press Enter to close..."
