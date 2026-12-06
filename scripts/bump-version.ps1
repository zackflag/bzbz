param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^v?\d+\.\d+\.\d+$')]
    [string]$Version
)

$clean = $Version.Trim().TrimStart('v', 'V')
$parts = $clean.Split('.')
$major = [int]$parts[0]
$minor = [int]$parts[1]
$patch = [int]$parts[2]

if ($minor -gt 99 -or $patch -gt 99) {
    throw "MINOR and PATCH must stay within 0..99 to preserve monotonic versionCode ($clean)."
}

$code = $major * 10000 + $minor * 100 + $patch
$repoRoot = Split-Path -Parent $PSScriptRoot
$propsPath = Join-Path $repoRoot "gradle.properties"
$changelogPath = Join-Path $repoRoot "CHANGELOG.md"

$propsLines = Get-Content -Path $propsPath -Encoding UTF8 | ForEach-Object {
    if ($_ -match '^versionCode=') { "versionCode=$code" }
    elseif ($_ -match '^versionName=') { "versionName=$clean" }
    else { $_ }
}
Set-Content -Path $propsPath -Value $propsLines -Encoding UTF8

$changelog = Get-Content -Path $changelogPath -Raw -Encoding UTF8
if ($changelog -notmatch "(?m)^## $([regex]::Escape($clean))\s*$") {
    $today = Get-Date -Format "yyyy-MM-dd"
    $header = "# CHANGELOG`r`n`r`n## $clean ($today)`r`n`r`n1. TODO: 填写本版本更新说明`r`n"
    $updated = $changelog -replace '^# CHANGELOG\s*\r?\n\s*\r?\n', $header + "`r`n"
    Set-Content -Path $changelogPath -Value $updated -Encoding UTF8 -NoNewline
}

Write-Output "Updated versionName=$clean, versionCode=$code in gradle.properties and CHANGELOG.md"
