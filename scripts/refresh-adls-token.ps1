<#
  Writes an Entra ID access token for Azure Storage to .secrets/token, where the pipeline container reads it.
  The container has no signed-in user of its own, and shared-key access is disabled on the account.
  Without -Once it rewrites the token every 3 minutes until stopped. The Azure CLI hands back its cached token
  until that one is about to expire, so a token it returns can have only minutes left: a short interval is what
  keeps the file valid, and -Once alone can leave the pipeline with a token that expires soon after.
#>
param([switch] $Once)
$ErrorActionPreference = 'Stop'
$file = Join-Path (Split-Path -Parent $PSScriptRoot) '.secrets\token'
New-Item -ItemType Directory -Force (Split-Path -Parent $file) | Out-Null
do {
    $result = az account get-access-token --resource https://storage.azure.com/ --query '[accessToken, expiresOn]' -o tsv
    if (-not $result) { throw 'No token. Run "az login" first.' }
    $token, $expires = $result
    [System.IO.File]::WriteAllText($file, $token)
    Write-Host "$(Get-Date -Format HH:mm:ss) ADLS token written, valid until $expires"
    if (-not $Once) { Start-Sleep -Seconds 180 }
} while (-not $Once)
