<#
  Starts the local end-to-end stack: Event Hubs emulator, Azurite, Cosmos DB emulator, the pipeline and the publisher.

  -Lake adls   (default) the pipeline writes to the ADLS Gen2 account, under <filesystem>/<prefix>/.
               Needs "az login" as a user with Storage Blob Data Contributor on the container.
  -Lake local  the pipeline writes to ./lake-e2e and nothing leaves this machine.

  The Event Hubs emulator needs its licence accepted: put ACCEPT_EULA=Y in a .env file beside docker-compose.yml.
#>
param(
    [ValidateSet('adls', 'local')] [string] $Lake = 'adls',
    [string] $Prefix = 'e2e'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
New-Item -ItemType Directory -Force (Join-Path $root '.secrets') | Out-Null

if ($Lake -eq 'adls') {
    & (Join-Path $PSScriptRoot 'refresh-adls-token.ps1') -Once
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
    Write-Host 'The ADLS token lasts about an hour. For a longer run, keep scripts/refresh-adls-token.ps1 running in another terminal.'
}
