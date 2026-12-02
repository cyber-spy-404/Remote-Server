param(
    [int]$Port = 8080,
    [switch]$NoDiscord
)

$ErrorActionPreference = "Stop"
$relayDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$rootDir = Split-Path -Parent $relayDir

if (-not (Test-Path (Join-Path $relayDir "node_modules\ws"))) {
    Write-Host "Installing relay dependencies (ws)..." -ForegroundColor Cyan
    Push-Location $relayDir
    npm install --silent
    Pop-Location
}

$cloudflared = (Get-Command cloudflared -ErrorAction SilentlyContinue).Source
if (-not $cloudflared) {
    $fallback = "C:\Program Files (x86)\cloudflared\cloudflared.exe"
    if (Test-Path $fallback) { $cloudflared = $fallback }
}
if (-not $cloudflared) {
    throw "cloudflared.exe not found. Install cloudflared or add it to PATH."
}

$env:PORT = "$Port"
$nodeProc = Start-Process -FilePath "node" -ArgumentList "server.js" -WorkingDirectory $relayDir -PassThru -NoNewWindow

$webhookUrl = ""
$localPropsPath = Join-Path $rootDir "local.properties"
if (-not $NoDiscord -and (Test-Path $localPropsPath)) {
    foreach ($line in Get-Content $localPropsPath) {
        if ($line -match "^\s*discord\.webhook\s*=\s*(.+)$") {
            $webhookUrl = $Matches[1].Trim()
            break
        }
    }
}

Write-Host ""
Write-Host "=========================================================" -ForegroundColor Green
Write-Host " PC Browser Dashboard : http://localhost:$Port" -ForegroundColor Green
Write-Host " Starting Cloudflare Tunnel..." -ForegroundColor Yellow
Write-Host "=========================================================" -ForegroundColor Green

$announced = $false
$prevErrorAction = $ErrorActionPreference
try {
    $ErrorActionPreference = "Continue"
    & $cloudflared tunnel --url "http://localhost:$Port" 2>&1 | ForEach-Object {
        $line = if ($_ -is [System.Management.Automation.ErrorRecord]) { $_.Exception.Message } else { "$_" }
        if (-not $announced -and $line -match "(https://[a-zA-Z0-9-]+\.trycloudflare\.com)") {
            $tunnelUrl = $Matches[1]
            $announced = $true
            try { Set-Clipboard -Value $tunnelUrl } catch {}
            Write-Host ""
            Write-Host "=========================================================" -ForegroundColor Cyan
            Write-Host " RELAY TUNNEL READY (copied to clipboard!)" -ForegroundColor Cyan
            Write-Host " Open in PC browser : http://localhost:$Port" -ForegroundColor White
            Write-Host " Enter on Phone App : $tunnelUrl" -ForegroundColor Yellow
            Write-Host "=========================================================" -ForegroundColor Cyan
            Write-Host ""

            if ($webhookUrl -and $webhookUrl.StartsWith("https://")) {
                try {
                    $payload = @{ content = "**PC Relay Ready**`nPaste this Relay URL into the phone app:`n$tunnelUrl" } | ConvertTo-Json
                    Invoke-RestMethod -Method Post -Uri $webhookUrl -ContentType "application/json" -Body $payload | Out-Null
                    Write-Host "[relay] Sent Relay URL to Discord channel." -ForegroundColor DarkCyan
                } catch {
                    Write-Host "[relay] Failed to notify Discord: $($_.Exception.Message)" -ForegroundColor DarkYellow
                }
            }
        }
        Write-Host $line
    }
} finally {
    $ErrorActionPreference = $prevErrorAction
    if ($nodeProc -and -not $nodeProc.HasExited) {
        Stop-Process -Id $nodeProc.Id -Force -ErrorAction SilentlyContinue
    }
}
