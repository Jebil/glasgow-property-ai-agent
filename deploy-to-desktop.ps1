$ErrorActionPreference = "Stop"

$RepoDir = Split-Path -Parent $MyInvocation.MyCommand.Path
if (-not (Test-Path (Join-Path $RepoDir "pom.xml"))) {
    $RepoDir = "C:\Dev\glasgow-property-ai-agent"
}

$desktops = @(
    [Environment]::GetFolderPath('Desktop'),
    "$env:USERPROFILE\Desktop",
    "$env:USERPROFILE\OneDrive\Desktop"
) | Select-Object -Unique | Where-Object { $_ -and (Test-Path $_) }

foreach ($desktop in $desktops) {
    Write-Host "Deploying launcher to: $desktop"
    
    # 1. Remove any stale run-app.ps1 copy on Desktop so launchers always run the live repo script
    $stalePs1 = Join-Path $desktop "run-app.ps1"
    if (Test-Path $stalePs1) {
        Remove-Item -Path $stalePs1 -Force -ErrorAction SilentlyContinue
    }

    # 2. Deploy Start-Glasgow-Property-Agent.cmd pointing at the live repo run-app.ps1
    $destCmd = Join-Path $desktop "Start-Glasgow-Property-Agent.cmd"
    $repoPs1 = Join-Path $RepoDir "run-app.ps1"
    $cmdText = [System.IO.File]::ReadAllText((Join-Path $RepoDir "run-app.cmd"))
    $cmdText = $cmdText.Replace("C:\Dev\glasgow-property-ai-agent\run-app.ps1", $repoPs1)
    [System.IO.File]::WriteAllText($destCmd, $cmdText, [System.Text.Encoding]::ASCII)
    Unblock-File $destCmd -ErrorAction SilentlyContinue
    
    # 3. Create Windows Shortcut (.lnk)
    $wsh = New-Object -ComObject WScript.Shell
    try {
        $shortcutPath = Join-Path $desktop "Glasgow Property AI Agent.lnk"
        $shortcut = $wsh.CreateShortcut($shortcutPath)
        $shortcut.TargetPath = "powershell.exe"
        $shortcut.Arguments = "-NoLogo -NoProfile -ExecutionPolicy Bypass -File `"$(Join-Path $RepoDir 'run-app.ps1')`""
        $shortcut.WorkingDirectory = $RepoDir
        $shortcut.Description = "Launch Glasgow Property AI Agent"
        if (Test-Path "C:\Program Files\Google\Chrome\Application\chrome.exe") {
            $shortcut.IconLocation = "C:\Program Files\Google\Chrome\Application\chrome.exe,0"
        }
        $shortcut.Save()
    } finally {
        [System.Runtime.InteropServices.Marshal]::FinalReleaseComObject($wsh) | Out-Null
    }
    
    Write-Host "[OK] Desktop items successfully created at $desktop"
}
