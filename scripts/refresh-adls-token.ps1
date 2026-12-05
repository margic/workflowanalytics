<#
  Writes an Entra ID access token for Azure Storage to .secrets/token, where the pipeline container reads it.
  The container has no signed-in user of its own, and shared-key access is disabled on the account.
  Without -Once it refreshes the token every 30 minutes until stopped.
#>
param([switch] $Once)
$ErrorActionPreference = 'Stop'
$file = Join-Path (Split-Path -Parent $PSScriptRoot) '.secrets\token'
New-Item -ItemType Directory -Force (Split-Path -Parent $file) | Out-Null
do {
    $token = az account get-access-token --resource https://storage.azure.com/ --query accessToken -o tsv
    if (-not $token) { throw 'No token. Run "az login" first.' }
    [System.IO.File]::WriteAllText($file, $token)
    Write-Host "$(Get-Date -Format HH:mm:ss) ADLS token written"
    if (-not $Once) { Start-Sleep -Seconds 1800 }
} while (-not $Once)
