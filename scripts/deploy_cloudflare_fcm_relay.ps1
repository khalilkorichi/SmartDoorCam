<#
.SYNOPSIS
  Deploys SmartDoorCam's Zero-Knowledge E2EE Firebase FCM Relay to Cloudflare Workers (Free Tier $0/mo, 24/7).
  100% independent of Rust and the home PC. ZERO secrets ever written into Git.

.PARAMETER ServiceAccountPath
  Path to local gitignored Firebase Admin SDK JSON (auto-detects rust-app/data/firebase-service-account.json and rust-app/firebase-service-account.json).

.PARAMETER RelayToken
  Optional custom Bearer token (>= 16 chars). If omitted, reuses existing local gitignored .dev.vars token
  (preventing accidental key-wrap rotation!) or generates a fresh 256-bit hex token on first deploy.

.PARAMETER WorkerName
  Cloudflare Worker name (default: smartdoorcam-fcm-relay).
#>
param(
    [string]$ServiceAccountPath = "",
    [string]$RelayToken = "",
    [string]$WorkerName = "smartdoorcam-fcm-relay"
)

$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$repoRoot = Split-Path -Parent $PSScriptRoot
$workerDir = Join-Path $repoRoot "cloudflare-fcm-relay"
$localConfig = Join-Path $workerDir "wrangler.local.toml"
$devVarsFile = Join-Path $workerDir ".dev.vars"

if ([string]::IsNullOrWhiteSpace($ServiceAccountPath)) {
    $candidates = @(
        (Join-Path $repoRoot "rust-app\data\firebase-service-account.json"),
        (Join-Path $repoRoot "rust-app\firebase-service-account.json"),
        (Join-Path $repoRoot "data\firebase-service-account.json")
    )
    $found = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
    if ($found) { $ServiceAccountPath = $found }
}

if ([string]::IsNullOrWhiteSpace($ServiceAccountPath) -or -not (Test-Path $ServiceAccountPath)) {
    throw "Firebase service account JSON not found. Place it at rust-app\firebase-service-account.json or pass -ServiceAccountPath."
}

function Invoke-NativeCapture {
    param([string]$FileName, [string[]]$Arguments)
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $out = & $FileName @Arguments 2>&1 | Out-String
        return @{ ExitCode = $LASTEXITCODE; Output = $out }
    } finally {
        $ErrorActionPreference = $prevPref
    }
}

function Set-WranglerSecretUtf8NoCrlf {
    param([string]$SecretName, [string]$SecretValue, [string]$ConfigPath, [string]$WorkingDir)
    $npxCmd = (Get-Command npx.cmd -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source)
    if (-not $npxCmd) { $npxCmd = "cmd.exe" }
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    if ($npxCmd -like "*.cmd") {
        $psi.FileName = "cmd.exe"
        $psi.Arguments = "/c npx wrangler secret put $SecretName --config `"$ConfigPath`""
    } else {
        $psi.FileName = $npxCmd
        $psi.Arguments = "wrangler secret put $SecretName --config `"$ConfigPath`""
    }
    $psi.WorkingDirectory = $WorkingDir
    $psi.UseShellExecute = $false
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8

    $proc = [System.Diagnostics.Process]::Start($psi)
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    $writer = New-Object System.IO.StreamWriter($proc.StandardInput.BaseStream, $utf8NoBom)
    # Write exact bytes with ZERO trailing \r\n so Worker secret matches cleanly!
    $writer.Write($SecretValue)
    $writer.Flush()
    $writer.Close()
    $stdout = $proc.StandardOutput.ReadToEnd()
    $stderr = $proc.StandardError.ReadToEnd()
    $proc.WaitForExit()
    if ($proc.ExitCode -ne 0) {
        throw "wrangler secret put $SecretName failed (exit $($proc.ExitCode)):`n$stdout`n$stderr"
    }
}

Push-Location $workerDir
try {
    Write-Host "=== 1. Checking Cloudflare Wrangler Authentication ==="
    $who = Invoke-NativeCapture "npx.cmd" @("wrangler", "whoami")
    if ($who.ExitCode -ne 0 -or $who.Output -match "not authenticated") {
        Write-Host "Not signed in to Cloudflare yet. Opening browser login via wrangler..."
        $prevPref = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        & npx.cmd wrangler login
        $loginEc = $LASTEXITCODE
        $ErrorActionPreference = $prevPref
        if ($loginEc -ne 0) { throw "Cloudflare login failed (exit $loginEc)." }
    }

    Write-Host "=== 2. Running Local Zero-Knowledge Worker Unit Tests ==="
    $testRes = Invoke-NativeCapture "node" @("--test", "test/worker.test.mjs")
    Write-Host $testRes.Output
    if ($testRes.ExitCode -ne 0) { throw "Worker unit tests failed!" }

    Write-Host "=== 3. Ensuring Cloudflare KV Namespace (FCM_KV) ==="
    $kvListRes = Invoke-NativeCapture "npx.cmd" @("wrangler", "kv", "namespace", "list")
    $kvId = ""
    if ($kvListRes.ExitCode -eq 0) {
        try {
            $jsonStart = $kvListRes.Output.IndexOf("[")
            if ($jsonStart -ge 0) {
                $kvArr = $kvListRes.Output.Substring($jsonStart) | ConvertFrom-Json
                $existing = $kvArr | Where-Object {
                    ($_.title -eq "$WorkerName-FCM_KV" -or $_.title -eq "FCM_KV") -and ($_.title -notlike "*preview*")
                } | Select-Object -First 1
                if ($existing) { $kvId = $existing.id }
            }
        } catch { }
    }

    if (-not $kvId) {
        $createRes = Invoke-NativeCapture "npx.cmd" @("wrangler", "kv", "namespace", "create", "FCM_KV")
        if ($createRes.Output -match '"id"\s*:\s*"([0-9a-f]{32})"') {
            $kvId = $matches[1]
        } elseif ($createRes.Output -match 'id\s*=\s*"([0-9a-f]{32})"') {
            $kvId = $matches[1]
        } else {
            throw "Could not determine KV namespace ID from wrangler output:`n$($createRes.Output)"
        }
    }
    Write-Host "FCM_KV_ID=$kvId"

    # Write gitignored wrangler.local.toml with real KV namespace ID (never tracked in Git!)
    $toml = @"
name = "$WorkerName"
main = "src/worker.js"
compatibility_date = "2025-10-01"

[[kv_namespaces]]
binding = "FCM_KV"
id = "$kvId"

[triggers]
crons = ["*/10 * * * *"]

[[durable_objects.bindings]]
name = "CAMNODE_HUB"
class_name = "CamNodeHub"

[[migrations]]
tag = "v1-camnode-hub"
new_sqlite_classes = ["CamNodeHub"]
"@
    [System.IO.File]::WriteAllText($localConfig, $toml, (New-Object System.Text.UTF8Encoding($false)))

    Write-Host "=== 4. Deploying Worker Code ==="
    $deployRes = Invoke-NativeCapture "npx.cmd" @("wrangler", "deploy", "--config", "wrangler.local.toml")
    Write-Host $deployRes.Output
    if ($deployRes.ExitCode -ne 0) { throw "Wrangler deploy failed!" }

    $workerUrl = ""
    if ($deployRes.Output -match '(https://[a-z0-9-]+\.[a-z0-9-]+\.workers\.dev)') {
        $workerUrl = $matches[1]
    }

    Write-Host "=== 5. Uploading Encrypted Cloudflare Secrets (ZERO Secrets in Git) ==="
    if (-not [string]::IsNullOrWhiteSpace($RelayToken)) {
        $RelayToken = $RelayToken.Trim()
        if ($RelayToken.Length -lt 16) {
            throw "RelayToken must be at least 16 characters long."
        }
    } else {
        # Reuse existing gitignored local token if present so re-deploys do NOT rotate and break sealed KV keys!
        if (Test-Path $devVarsFile) {
            $existingLine = Select-String -Path $devVarsFile -Pattern '^RELAY_API_TOKEN=(.+)$' | Select-Object -First 1
            if ($existingLine) {
                $RelayToken = $existingLine.Matches[0].Groups[1].Value.Trim()
                Write-Host "Reusing existing RELAY_API_TOKEN from gitignored cloudflare-fcm-relay\.dev.vars"
            }
        }
        if ([string]::IsNullOrWhiteSpace($RelayToken)) {
            $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
            try {
                $bytes = New-Object byte[] 32
                $rng.GetBytes($bytes)
                $RelayToken = ([BitConverter]::ToString($bytes) -replace '-', '').ToLowerInvariant()
            } finally {
                $rng.Dispose()
            }
            [System.IO.File]::WriteAllText($devVarsFile, "RELAY_API_TOKEN=$RelayToken`n", (New-Object System.Text.UTF8Encoding($false)))
            Write-Host "Generated new 256-bit RELAY_API_TOKEN and saved locally in gitignored cloudflare-fcm-relay\.dev.vars"
        }
    }

    $saContent = [System.IO.File]::ReadAllText($ServiceAccountPath, [System.Text.Encoding]::UTF8).Trim()
    Set-WranglerSecretUtf8NoCrlf -SecretName "FIREBASE_SERVICE_ACCOUNT_JSON" -SecretValue $saContent -ConfigPath $localConfig -WorkingDir $workerDir
    Set-WranglerSecretUtf8NoCrlf -SecretName "RELAY_API_TOKEN" -SecretValue $RelayToken -ConfigPath $localConfig -WorkingDir $workerDir

    Write-Host "=== 6. Verifying Live Deployment ==="
    if ($workerUrl) {
        $health = Invoke-RestMethod -Uri "$workerUrl/health" -Method GET -TimeoutSec 15
        Write-Host "HEALTH_OK=$($health.ok) ZERO_KNOWLEDGE=$($health.zero_knowledge)"
        $status = Invoke-RestMethod -Uri "$workerUrl/api/fcm/status" -Method GET -Headers @{ Authorization = "Bearer $RelayToken" } -TimeoutSec 15
        Write-Host "STATUS_OK=$($status.ok) CONFIGURED=$($status.configured) PROJECT=$($status.project_id) DEVICES=$($status.device_count)"
        Write-Host ""
        Write-Host "============================================================"
        Write-Host "WORKER_URL=$workerUrl"
        Write-Host "RELAY_API_TOKEN saved locally in: $devVarsFile"
        Write-Host "============================================================"
    }
} finally {
    Pop-Location
}
