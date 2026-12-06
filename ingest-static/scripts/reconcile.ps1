param(
    [string]$BaseUrl = "http://localhost:8080/ingest-static"
)

$ErrorActionPreference = "Stop"
$url = "$($BaseUrl.TrimEnd('/'))/api/v1/ingest/manifest/reconcile"

Write-Host "Running manifest reconciliation against $url ..."
$report = Invoke-RestMethod -Uri $url -Method Get

Write-Host ""
Write-Host "Manifest documents     : $($report.manifestCount)"
Write-Host "Vector store documents : $($report.vectorStoreDocCount)"
Write-Host "Drift count            : $($report.driftCount)"
Write-Host "In sync                : $($report.inSync)"
Write-Host "Message                : $($report.message)"

if (-not $report.inSync) {
    if ($report.missingInVectorStore.Count -gt 0) {
        Write-Host "Missing in vector store: $($report.missingInVectorStore -join ', ')" -ForegroundColor Yellow
    }
    if ($report.missingInManifest.Count -gt 0) {
        Write-Host "Missing in manifest    : $($report.missingInManifest -join ', ')" -ForegroundColor Yellow
    }
    if ($report.mismatchedEntries.Count -gt 0) {
        Write-Host "Mismatched entries:" -ForegroundColor Yellow
        $report.mismatchedEntries | Format-Table -AutoSize
    }
    exit 1
}

exit 0
