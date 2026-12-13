#requires -Version 7.4
[CmdletBinding()]
param(
    [string]$KeyDirectory = (Join-Path ([Environment]::GetFolderPath('LocalApplicationData')) 'ARETE-Research-signing'),
    [Parameter(Mandatory)][string]$BackupDirectory,
    [switch]$CheckOnly,
    [switch]$ConfigureGitHub,
    [switch]$Create,
    [Security.SecureString]$ApkPassword,
    [Security.SecureString]$MetadataPassword
)
$ErrorActionPreference = 'Stop'
if ($CheckOnly -and ($Create -or $ConfigureGitHub)) { throw 'Режим -CheckOnly не меняет файлы или GitHub.' }

function OutsideGit([string]$Path) {
    $full = [IO.Path]::GetFullPath($Path)
    for ($cursor = $full; $cursor; $cursor = [IO.Path]::GetDirectoryName($cursor)) {
        $marker = Join-Path $cursor '.git'
        if ((Test-Path -LiteralPath $marker -PathType Leaf) -or (Test-Path -LiteralPath (Join-Path $marker HEAD)) -or
            ((Test-Path -LiteralPath $cursor) -and ((Get-Item -LiteralPath $cursor -Force).Attributes -band [IO.FileAttributes]::ReparsePoint))) {
            throw 'Выберите прямой путь вне рабочей копии Git, без ссылок и junction.'
        }
    }
    return $full
}
function Set-GitHubSecret([string]$Environment, [string]$Name, [string]$Value) {
    $info = [Diagnostics.ProcessStartInfo]::new((Get-Command gh -CommandType Application | Select-Object -First 1).Source)
    $info.UseShellExecute = $false
    $info.RedirectStandardInput = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    foreach ($arg in @('secret','set',$Name,'--repo','Chartedkey/ARETE','--env',$Environment)) { $info.ArgumentList.Add($arg) }
    $process = [Diagnostics.Process]::Start($info)
    try {
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        $process.StandardInput.Write($Value)
        $process.StandardInput.Close()
        $process.WaitForExit()
        [void]$stdout.GetAwaiter().GetResult()
        [void]$stderr.GetAwaiter().GetResult()
        if ($process.ExitCode -ne 0) { throw "GitHub не принял секрет $Name в $Environment." }
    } finally { $process.Dispose() }
}
if ($ConfigureGitHub) {
    if (!(Get-Command gh -CommandType Application -ErrorAction SilentlyContinue)) {
        throw 'Установите GitHub CLI с https://cli.github.com/ и выполните gh auth login.'
    }
    $login = & gh api user --jq .login
    if ($LASTEXITCODE -ne 0 -or $login -ine 'Chartedkey') { throw 'Войдите в GitHub CLI под владельцем Chartedkey.' }
    $protected = & gh api repos/Chartedkey/ARETE/branches/main --jq .protected
    if ($LASTEXITCODE -ne 0 -or $protected -ne 'true') { throw 'Сначала защитите ветку main в GitHub.' }
    foreach ($environment in @('research-release','research-metadata-renewal')) {
        $rules = & gh api --paginate "repos/Chartedkey/ARETE/environments/$environment/deployment-branch-policies" --jq '.branch_policies[] | [.name,.type] | join(":")'
        if ($LASTEXITCODE -ne 0 -or @($rules).Count -ne 1 -or $rules -cne 'main:branch') {
            throw "Окружение $environment должно допускать только защищённую ветку main."
        }
    }
}
$keytool = Get-Command keytool -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
if (!$keytool) { throw 'Установите JDK 17 с https://adoptium.net/temurin/releases/ и добавьте bin в PATH. Android Studio не требуется.' }
$KeyDirectory = (OutsideGit $KeyDirectory).TrimEnd([IO.Path]::DirectorySeparatorChar)
$BackupDirectory = (OutsideGit $BackupDirectory).TrimEnd([IO.Path]::DirectorySeparatorChar)
$separator = [IO.Path]::DirectorySeparatorChar
if (!$KeyDirectory -or !$BackupDirectory -or $KeyDirectory -ieq $BackupDirectory -or
    $KeyDirectory.StartsWith($BackupDirectory + $separator, [StringComparison]::OrdinalIgnoreCase) -or
    $BackupDirectory.StartsWith($KeyDirectory + $separator, [StringComparison]::OrdinalIgnoreCase)) {
    throw 'Основной каталог и каталог резервных копий должны быть раздельными.'
}

if (!('AreteSigningKeys' -as [type])) {
    Add-Type -TypeDefinition @'
using System;
using System.IO;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

public static class AreteSigningKeys {
    public static void CreateMetadata(string path, string pass) {
        using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var pbe = new PbeParameters(PbeEncryptionAlgorithm.Aes256Cbc, HashAlgorithmName.SHA256, 200000);
        using var file = new FileStream(path, FileMode.CreateNew);
        using var writer = new StreamWriter(file);
        writer.Write(PemEncoding.WriteString("ENCRYPTED PRIVATE KEY", key.ExportEncryptedPkcs8PrivateKey(pass, pbe)));
    }
    public static string MetadataPublic(string path, string pass) {
        using var key = ECDsa.Create();
        key.ImportFromEncryptedPem(File.ReadAllText(path), pass);
        if (key.ExportParameters(false).Curve.Oid.Value != "1.2.840.10045.3.1.7") throw new CryptographicException("Expected P-256.");
        var pub = key.ExportSubjectPublicKeyInfo();
        using var verifier = ECDsa.Create();
        verifier.ImportSubjectPublicKeyInfo(pub, out _);
        var data = RandomNumberGenerator.GetBytes(32);
        if (!verifier.VerifyData(data, key.SignData(data, HashAlgorithmName.SHA256), HashAlgorithmName.SHA256))
            throw new CryptographicException("Metadata key recovery failed.");
        return Convert.ToBase64String(pub);
    }
    public static string ApkCertificate(string path, string pass) {
#pragma warning disable SYSLIB0057
        using var cert = new X509Certificate2(File.ReadAllBytes(path), pass, X509KeyStorageFlags.EphemeralKeySet);
#pragma warning restore SYSLIB0057
        using var key = cert.GetRSAPrivateKey();
        using var verifier = cert.GetRSAPublicKey();
        if (key == null || verifier == null || key.KeySize != 3072 ||
            DateTime.UtcNow < cert.NotBefore.ToUniversalTime() || DateTime.UtcNow > cert.NotAfter.ToUniversalTime())
            throw new CryptographicException("Expected valid RSA 3072.");
        var data = RandomNumberGenerator.GetBytes(32);
        if (!verifier.VerifyData(data, key.SignData(data, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1),
                                HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1))
            throw new CryptographicException("APK key recovery failed.");
        return Convert.ToBase64String(cert.RawData);
    }
    public static string Pin(string data) => Convert.ToHexString(SHA256.HashData(Convert.FromBase64String(data))).ToLowerInvariant();
}
'@
}

$apk = OutsideGit (Join-Path $KeyDirectory 'arete-research-apk.p12')
$metadata = OutsideGit (Join-Path $KeyDirectory 'arete-research-metadata.pem')
$apkBackup = OutsideGit (Join-Path $BackupDirectory 'arete-research-apk.p12')
$metadataBackup = OutsideGit (Join-Path $BackupDirectory 'arete-research-metadata.pem')
$configPath = OutsideGit (Join-Path $KeyDirectory 'research-update-trust.json')
$exists = Test-Path -LiteralPath $apk
if ($exists -ne (Test-Path -LiteralPath $metadata)) { throw 'Восстановите отсутствующий ключ из резервной копии.' }
if (!$exists) {
    if ($CheckOnly -or (Test-Path -LiteralPath $apkBackup) -or (Test-Path -LiteralPath $metadataBackup) -or
        (Test-Path -LiteralPath $configPath)) { throw 'Проверьте пути. При наличии предыдущей конфигурации восстановите её из копии.' }
    if (!$Create -and (Read-Host 'Для создания постоянных ключей введите СОЗДАТЬ') -cne 'СОЗДАТЬ') { return }
}
if (!$ApkPassword) { $ApkPassword = Read-Host 'Пароль PKCS12 из менеджера паролей' -AsSecureString }
if (!$MetadataPassword) { $MetadataPassword = Read-Host 'Отдельный пароль ключа метаданных' -AsSecureString }
$apkText = [Net.NetworkCredential]::new('', $ApkPassword).Password
$metadataText = [Net.NetworkCredential]::new('', $MetadataPassword).Password
if ($apkText.Length -lt 12 -or $metadataText.Length -lt 12 -or $apkText -ceq $metadataText) {
    throw 'Нужны два разных пароля длиной не менее 12 символов.'
}
$stage = $null
try {
    $env:ARETE_SETUP_P12_PASSWORD = $apkText
    if (!$exists) {
        $stage = Join-Path $KeyDirectory ('.new-' + [Guid]::NewGuid().ToString('N'))
        [void][IO.Directory]::CreateDirectory($stage)
        $tempApk = Join-Path $stage apk.p12
        $tempMetadata = Join-Path $stage metadata.pem
        $keyArgs = @('-genkeypair','-storetype','PKCS12','-keystore',$tempApk,'-alias','arete-research','-keyalg','RSA',
            '-keysize','3072','-validity','12000','-dname','CN=ARETE Research','-storepass:env','ARETE_SETUP_P12_PASSWORD')
        & $keytool.Source @keyArgs *> $null
        if ($LASTEXITCODE -ne 0) { throw 'JDK не создал PKCS12. Проверьте версию JDK и права на каталог.' }
        [AreteSigningKeys]::CreateMetadata($tempMetadata, $metadataText)
        [void][AreteSigningKeys]::ApkCertificate($tempApk, $apkText)
        [void][AreteSigningKeys]::MetadataPublic($tempMetadata, $metadataText)
        [IO.File]::Move($tempApk, $apk)
        [IO.File]::Move($tempMetadata, $metadata)
    }
    & $keytool.Source -list -storetype PKCS12 -keystore $apk -alias arete-research -storepass:env ARETE_SETUP_P12_PASSWORD *> $null
    if ($LASTEXITCODE -ne 0) { throw 'Не удалось прочитать alias arete-research в PKCS12.' }
    $certificate = [AreteSigningKeys]::ApkCertificate($apk, $apkText)
    $spki = [AreteSigningKeys]::MetadataPublic($metadata, $metadataText)
    $apkPin = [AreteSigningKeys]::Pin($certificate)
    if (!$CheckOnly) {
        [void][IO.Directory]::CreateDirectory($BackupDirectory)
        if (!(Test-Path -LiteralPath $apkBackup)) { [IO.File]::Copy($apk, $apkBackup, $false) }
        if (!(Test-Path -LiteralPath $metadataBackup)) { [IO.File]::Copy($metadata, $metadataBackup, $false) }
    }
    if ([AreteSigningKeys]::ApkCertificate($apkBackup, $apkText) -cne $certificate -or
        [AreteSigningKeys]::MetadataPublic($metadataBackup, $metadataText) -cne $spki) {
        throw 'Резервные копии относятся к другой подписи.'
    }
    if (Test-Path -LiteralPath $configPath) {
        $prior = Get-Content -LiteralPath $configPath -Raw | ConvertFrom-Json
        if ($prior.keyId -cne 'research-index-1' -or $prior.metadataSpkiBase64 -cne $spki -or $prior.apkCertificateSha256 -cne $apkPin) {
            throw 'Публичная конфигурация не соответствует ключам.'
        }
    } elseif (!$CheckOnly) {
        $config = [ordered]@{ keyId = 'research-index-1'; metadataSpkiBase64 = $spki; apkCertificateSha256 = $apkPin }
        $file = [IO.File]::Open($configPath, [IO.FileMode]::CreateNew)
        try {
            $bytes = [Text.Encoding]::UTF8.GetBytes(($config | ConvertTo-Json) + [Environment]::NewLine)
            $file.Write($bytes, 0, $bytes.Length)
        } finally { $file.Dispose() }
    } else { throw 'Публичная конфигурация отсутствует.' }

    if ($ConfigureGitHub) {
        foreach ($environment in @('research-release','research-metadata-renewal')) {
            $names = & gh secret list --repo Chartedkey/ARETE --env $environment --json name --jq '.[].name'
            if ($LASTEXITCODE -ne 0 -or ($environment -eq 'research-metadata-renewal' -and ($names -match '^RESEARCH_APK_'))) {
                throw "Список секретов $environment не прошёл предварительную проверку."
            }
            $values = @{
                RESEARCH_METADATA_KEY_B64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes($metadata))
                RESEARCH_METADATA_KEY_PASSWORD = $metadataText
            }
            if ($environment -eq 'research-release') {
                $values.RESEARCH_APK_STORE_B64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes($apk))
                $values.RESEARCH_APK_STORE_PASSWORD = $apkText
            }
            foreach ($name in $values.Keys) {
                if ($name -notin $names) { Set-GitHubSecret $environment $name $values[$name] }
            }
            $names = & gh secret list --repo Chartedkey/ARETE --env $environment --json name --jq '.[].name'
            if ($LASTEXITCODE -ne 0 -or 'RESEARCH_METADATA_KEY_B64' -notin $names -or 'RESEARCH_METADATA_KEY_PASSWORD' -notin $names -or
                ($environment -eq 'research-release' -and
                    ('RESEARCH_APK_STORE_B64' -notin $names -or 'RESEARCH_APK_STORE_PASSWORD' -notin $names)) -or
                ($environment -eq 'research-metadata-renewal' -and ($names -match '^RESEARCH_APK_'))) {
                throw "Список секретов $environment не прошёл проверку."
            }
        }
        Write-Output 'GitHub подтвердил наличие секретов по именам.'
    }
    Write-Output "Пробная подпись после восстановления прошла. Публичный файл: $configPath"
    Write-Output "SHA-256 сертификата APK: $apkPin"
    Write-Output "SHA-256 публичного ключа метаданных: $([AreteSigningKeys]::Pin($spki))"
} finally {
    Remove-Item Env:ARETE_SETUP_P12_PASSWORD -ErrorAction SilentlyContinue
    if ($stage -and (Test-Path -LiteralPath $stage)) { Remove-Item -LiteralPath $stage -Recurse -Force }
    $apkText = $null
    $metadataText = $null
}
