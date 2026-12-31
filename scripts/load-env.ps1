param([string]$Path = (Join-Path (Split-Path -Parent $PSScriptRoot) '.env.local'))
$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $Path)) { return }
$allowed = @(
    'AGENT_API_KEY', 'AGENT_BASE_URL', 'AGENT_MODEL', 'AGENT_EXTRA_BODY_JSON',
    'AGENT_TIMEOUT_SECONDS', 'AGENT_ROUND_TIMEOUT_SECONDS',
    'EMBEDDING_BASE_URL', 'EMBEDDING_API_KEY', 'EMBEDDING_MODEL', 'EMBEDDING_MIN_SIMILARITY',
    'PROMETHEUS_BASE_URL', 'PROMETHEUS_BEARER_TOKEN', 'PROMETHEUS_QUERIES_FILE',
    'LOKI_BASE_URL', 'LOKI_BEARER_TOKEN', 'LOKI_TENANT',
    'ALERT_WEBHOOK_TOKEN', 'LIVE_ALERT_MODE', 'LIVE_RUNBOOK_DIR', 'LIVE_PUBLIC_URL',
    'NOTIFY_CHANNEL', 'NOTIFY_WEBHOOK_URL', 'NOTIFY_SECRET'
)
$seen = @{}
$values = @{}
$lineNumber = 0
foreach ($line in Get-Content -LiteralPath $Path -Encoding utf8) {
    $lineNumber++
    $text = $line.Trim()
    if (-not $text -or $text.StartsWith('#')) { continue }
    if ($text -notmatch '^([A-Z_]+)\s*=(.*)$') { throw "Invalid local configuration at line $lineNumber. Expected NAME=value." }
    $name = $Matches[1]
    $value = $Matches[2].Trim()
    if ($name -notin $allowed -or $seen.ContainsKey($name)) {
        throw "Unsupported or duplicate variable at local configuration line $lineNumber."
    }
    $seen[$name] = $true
    $doubleQuoted = $value.StartsWith('"') -and $value.EndsWith('"')
    $singleQuoted = $value.StartsWith("'") -and $value.EndsWith("'")
    if ($value.Length -ge 2 -and ($doubleQuoted -or $singleQuoted)) {
        $value = $value.Substring(1, $value.Length - 2)
    }
    if ($value) { $values[$name] = $value }
}
# Parse the whole file first. Never evaluate configuration as PowerShell code or print its contents.
foreach ($name in $values.Keys) { [Environment]::SetEnvironmentVariable($name, $values[$name], 'Process') }
