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
    Write-Output 'Синтетические ключи созданы, повторный запуск сохранил файлы, восстановление и отказ неверного пароля проверены.'
} finally {
    if (Test-Path -LiteralPath $root) { Remove-Item -LiteralPath $root -Recurse -Force }
}
