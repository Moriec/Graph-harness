#requires -Version 7.0
param([switch]$ProbeOnly)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
if (-not $IsWindows) {
    throw 'Run this smoke in native PowerShell on the Windows host.'
}

$windows = Get-CimInstance Win32_OperatingSystem -Property Caption, Version, ProductType
Write-Output "Host: $($windows.Caption) $($windows.Version)"
Write-Output "Host PowerShell: $($PSVersionTable.PSVersion)"

if ($ProbeOnly) {
    foreach ($arguments in @('--version', '--status', '--list --verbose')) {
        $wslCommandLine = $arguments -split ' '
        $description = (& wsl.exe @wslCommandLine 2>&1 | Out-String).Replace([string][char]0, '').Trim()
        Write-Output "wsl $arguments (exit $LASTEXITCODE)"
        Write-Output $description
    }
    $kernel = (& wsl.exe --system --exec uname -s 2>&1 | Out-String).Replace([string][char]0, '').Trim()
    Write-Output "wsl --system --exec uname -s (exit $LASTEXITCODE)"
    Write-Output $kernel
}

$engine = & docker.exe info --format '{{.OSType}}|{{.OperatingSystem}}|{{.ServerVersion}}' 2>&1
$engineExit = $LASTEXITCODE
if ($engineExit -ne 0) {
    Write-Output "Docker engine query failed (exit $engineExit)."
    if ($ProbeOnly) { return }
    throw 'Start Docker Desktop with Linux containers.'
}
$os, $engineName, $engineVersion = ([string]($engine | Select-Object -Last 1)) -split '\|', 3
Write-Output "Docker server: $os | $engineName | $engineVersion"
$endpoint = & docker.exe context inspect --format '{{.Endpoints.docker.Host}}' 2>&1
$localPipe = $LASTEXITCODE -eq 0 -and ([string]$endpoint -match '^npipe:/+\./pipe/')
Write-Output "Local Docker named pipe: $localPipe"
if ($ProbeOnly) { return }

if ($windows.ProductType -ne 1 -or $os -ne 'linux' -or $engineName -notmatch 'Docker Desktop' -or
    -not $localPipe -or $env:DOCKER_HOST) {
    throw 'Use Docker Desktop Linux containers on the Windows workstation with its local named-pipe context.'
}

$maven = & mvn.cmd --version 2>&1 | Out-String
if ($LASTEXITCODE -ne 0 -or $maven -notmatch '(?i)Java version:\s*25(?:[.,\s]|$)' -or
    $maven -notmatch '(?i)OS name:\s*"windows') {
    throw 'Maven must run natively on Windows with Java 25.'
}
$image = 'mcr.microsoft.com/powershell@sha256:62300a213a9293916333df2b014cd3a8f22fb0b0b65f2bb446aaf436bcf8c868'
& docker.exe image inspect --format '{{.Id}}' $image 2>$null
if ($LASTEXITCODE -ne 0) {
    & docker.exe pull $image
    if ($LASTEXITCODE -ne 0) { throw 'Could not load the pinned PowerShell image.' }
}

$pom = Join-Path $PSScriptRoot '../../backend/pom.xml'
$previousFlag = $env:HARNESS_PWSH_TEST
try {
    $env:HARNESS_PWSH_TEST = '1'
    & mvn.cmd --batch-mode --no-transfer-progress -f $pom '-Dtest=ContainerRunnerTest#executesPowerShellInLinuxContainer' test
    if ($LASTEXITCODE -ne 0) { throw "Windows PowerShell sandbox smoke failed (exit $LASTEXITCODE)." }
} finally {
    $env:HARNESS_PWSH_TEST = $previousFlag
}
