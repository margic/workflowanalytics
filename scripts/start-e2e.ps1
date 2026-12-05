<#
  Starts the local end-to-end stack: Event Hubs emulator, Azurite, Cosmos DB emulator, the pipeline and the publisher.

  -Lake adls   (default) the pipeline writes to the ADLS Gen2 account, under <filesystem>/<prefix>/.
               Needs "az login" as a user with Storage Blob Data Contributor on the container.
               Also opens a minimized window that keeps the pipeline's storage token fresh.
  -Lake local  the pipeline writes to ./lake-e2e and nothing leaves this machine.

  -RefreshTokenOnly  what that minimized window runs: it only renews the storage token, every 3 minutes,
                     until closed. Run it by hand if the window was closed while the stack is still up.

  The Event Hubs emulator needs its licence accepted: put ACCEPT_EULA=Y in a .env file beside docker-compose.yml.
#>
param(
    [ValidateSet('adls', 'local')] [string] $Lake = 'adls',
    [string] $Prefix = 'e2e',
    [switch] $RefreshTokenOnly
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
$secrets = Join-Path $root '.secrets'
New-Item -ItemType Directory -Force $secrets | Out-Null

<#
  Writes an Entra ID access token for Azure Storage to .secrets/token, where the pipeline container reads it.
  The container has no signed-in user of its own, and shared-key access is disabled on the account.
  Returns whether a token was written.
#>
function Write-AdlsToken {
    $result = az account get-access-token --resource https://storage.azure.com/ --query '[accessToken, expiresOn]' -o tsv
    if (-not $result) { return $false }
    $token, $expires = $result
    [System.IO.File]::WriteAllText((Join-Path $secrets 'token'), $token)
    Write-Host "$(Get-Date -Format HH:mm:ss) ADLS token written, valid until $expires"
    return $true
}

if ($RefreshTokenOnly) {
    # The Azure CLI hands back its cached token until that one is about to expire, so a token it returns can
    # have only minutes left: a short interval is what keeps the file valid.
    while ($true) {
        if (-not (Write-AdlsToken)) {
            # Keep going: one failed attempt (no network, or a sign-in that lapsed) should not end a long run.
            Write-Warning "$(Get-Date -Format HH:mm:ss) No token; the pipeline keeps the last one. Run ""az login"" if this repeats."
        }
        Start-Sleep -Seconds 180
    }
}

if ($Lake -eq 'adls') {
    if (-not (Write-AdlsToken)) { throw 'No token. Run "az login" first.' }
    # The token lasts about an hour and the pipeline cannot renew it, so keep it fresh from a second,
    # minimized window. Its process id is remembered so that a later run does not start another.
    $pidFile = Join-Path $secrets 'refresh.pid'
    $running = $false
    if (Test-Path $pidFile) {
        $existing = Get-Process -Id (Get-Content $pidFile) -ErrorAction SilentlyContinue
        $running = $null -ne $existing -and $existing.ProcessName -like 'powershell*'
    }
    if (-not $running) {
        $window = Start-Process powershell -WindowStyle Minimized -PassThru `
            -ArgumentList '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "`"$PSCommandPath`"", '-RefreshTokenOnly'
        Set-Content -Path $pidFile -Value $window.Id
    }
}
$env:LAKE_TYPE = $Lake
$env:ADLS_PREFIX = $Prefix
$ErrorActionPreference = 'Continue'   # docker reports progress on stderr
docker compose up -d --build
if ($LASTEXITCODE -ne 0) { throw "docker compose failed with exit code $LASTEXITCODE" }
Write-Host ''
Write-Host 'Timeline API:   http://localhost:8085/api/demo/recent-workflows'
Write-Host 'Cosmos explorer: https://localhost:1234'
Write-Host 'Logs:           docker compose logs -f pipeline publisher'
if ($Lake -eq 'adls') {
    Write-Host 'The ADLS token is renewed every 3 minutes by a minimized PowerShell window. Close that window when you stop the stack.'
}
