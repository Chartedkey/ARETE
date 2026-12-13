#requires -Version 7.4
$ErrorActionPreference = 'Stop'
$root = Join-Path ([IO.Path]::GetTempPath()) ('arete-test-' + [Guid]::NewGuid().ToString('N'))
$keys = Join-Path $root keys
$backup = Join-Path $root backup
$setup = Join-Path $PSScriptRoot setup-signing.ps1
$arguments = @{
    KeyDirectory = $keys
    BackupDirectory = $backup
    ApkPassword = (ConvertTo-SecureString ([Guid]::NewGuid().ToString('N')) -AsPlainText -Force)
    MetadataPassword = (ConvertTo-SecureString ([Guid]::NewGuid().ToString('N')) -AsPlainText -Force)
}
try {
    & $setup @arguments -Create
    $before = @(Get-ChildItem -LiteralPath $root -File -Recurse | Sort-Object FullName | ForEach-Object { (Get-FileHash -LiteralPath $_.FullName).Hash })
    & $setup @arguments
    & $setup @arguments -CheckOnly
    $after = @(Get-ChildItem -LiteralPath $root -File -Recurse | Sort-Object FullName | ForEach-Object { (Get-FileHash -LiteralPath $_.FullName).Hash })
    if ($before.Count -ne 5 -or ($before -join ',') -cne ($after -join ',')) { throw 'Повторный запуск изменил ключи или файлы резервной копии.' }
    $wrongPassword = $arguments.Clone()
    $wrongPassword.MetadataPassword = ConvertTo-SecureString ([Guid]::NewGuid().ToString('N')) -AsPlainText -Force
    $rejected = $false
    try { & $setup @wrongPassword -CheckOnly } catch { $rejected = $true }
    if (!$rejected) { throw 'Проверка приняла неправильный пароль резервной копии.' }
    $restore = Join-Path $root restored
    Copy-Item -LiteralPath $backup -Destination $restore -Recurse
    Copy-Item -LiteralPath (Join-Path $keys research-update-trust.json) -Destination $restore
    $restored = $arguments.Clone()
    $restored.KeyDirectory = $restore
    & $setup @restored -CheckOnly
    $guided = @{
        KeyDirectory = Join-Path $root guided-keys
        BackupDirectory = Join-Path $root guided-backup
        RecoveryPassphrase = ConvertTo-SecureString ([Guid]::NewGuid().ToString('N')) -AsPlainText -Force
    }
    & $setup @guided -Create
    $guidedFiles = @(Get-ChildItem -LiteralPath $guided.KeyDirectory,$guided.BackupDirectory -File -Recurse | Sort-Object FullName)
    $guidedHash = ($guidedFiles | Get-FileHash).Hash -join ','
    if ($guidedFiles.Count -ne 7) { throw 'Режим одной фразы должен включать обе зашифрованные копии и соль.' }
    & $setup @guided
    & $setup @guided -CheckOnly
    if (($guidedFiles | Get-FileHash).Hash -join ',' -cne $guidedHash) { throw 'Повторный запуск изменил подпись или соль.' }
    $guidedRestored = $guided.Clone()
    $guidedRestored.KeyDirectory = Join-Path $root guided-restored
    Copy-Item -LiteralPath $guided.BackupDirectory -Destination $guidedRestored.KeyDirectory -Recurse
    Copy-Item -LiteralPath (Join-Path $guided.KeyDirectory research-update-trust.json) -Destination $guidedRestored.KeyDirectory
    & $setup @guidedRestored -CheckOnly
    $wrongPhrase = $guidedRestored.Clone()
    $wrongPhrase.RecoveryPassphrase = ConvertTo-SecureString ([Guid]::NewGuid().ToString('N')) -AsPlainText -Force
    $rejectedPhrase = $false
    try { & $setup @wrongPhrase -CheckOnly } catch { $rejectedPhrase = $true }
    if (!$rejectedPhrase) { throw 'Проверка приняла неверную фразу восстановления.' }

    # Exercise the public-only draft workflow without GitHub credentials or remote writes.
    . $setup
    $publicPath = Join-Path $guided.KeyDirectory research-update-trust.json
    $expected = Get-Content -LiteralPath $publicPath -Raw | ConvertFrom-Json
    $script:mockState = @{ Main = ('a' * 40); Branch = 'feat/research-public-trust'; BranchCommit = $null; MainTrust = $null; DraftTrust = $null }
    $script:mockWrites = 0
    $script:mockOpen = $false
    function Get-AreteGitHubSetupState { return $script:mockState.Clone() }
    function Invoke-AreteGitHub($Arguments, [string]$Json) {
        $endpoint = $Arguments[-1]
        if ($endpoint -like '*pulls?*') {
            if (!$script:mockOpen) { return '[]' }
            return '[{"html_url":"https://github.com/Chartedkey/ARETE/pull/42","draft":true}]'
        }
        $request = $Json | ConvertFrom-Json
        $script:mockWrites++
        switch -Wildcard ($endpoint) {
            '*/git/refs' {
                if ($request.ref -cne 'refs/heads/feat/research-public-trust' -or $request.sha -cne ('a' * 40)) { throw 'Wrong branch request.' }
                $script:mockState.BranchCommit = $request.sha
            }
            '*/contents/*' {
                if ($endpoint -notlike '*/contents/android/research/app/release-trust/research-update-trust.json') { throw 'Unexpected file upload.' }
                $uploaded = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($request.content))
                if ($uploaded -cne [IO.File]::ReadAllText($publicPath)) { throw 'Setup sent data beyond the public configuration.' }
                $script:mockState.DraftTrust = $uploaded | ConvertFrom-Json
            }
            '*/pulls' {
                if (!$request.draft -or $request.base -cne 'main') { throw 'The PR must remain a draft.' }
                $script:mockOpen = $true
                return '{"html_url":"https://github.com/Chartedkey/ARETE/pull/42","draft":true}'
            }
            default { throw 'Unexpected GitHub write.' }
        }
        return '{}'
    }
    New-AreteTrustDraft $expected $publicPath
    New-AreteTrustDraft $expected $publicPath
    if ($script:mockWrites -ne 3) { throw 'Repeat setup attempted to write to GitHub again.' }
    $script:mockState.MainTrust = @{ keyId = 'wrong' } | ConvertTo-Json | ConvertFrom-Json
    $rejectedTrust = $false
    try { New-AreteTrustDraft $expected $publicPath } catch { $rejectedTrust = $true }
    if (!$rejectedTrust -or $script:mockWrites -ne 3) { throw 'Setup attempted to change previously published trust.' }
    Write-Output 'Проверены одна фраза, резервная копия, повторный запуск и черновой PR строго для публичного файла.'
    Write-Output 'Синтетические ключи созданы, повторный запуск сохранил файлы, восстановление и отказ неверного пароля проверены.'
} finally {
    if (Test-Path -LiteralPath $root) { Remove-Item -LiteralPath $root -Recurse -Force }
}
