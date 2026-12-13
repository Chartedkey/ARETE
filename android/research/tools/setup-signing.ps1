#requires -Version 5.1
[CmdletBinding()]
param(
    [string]$KeyDirectory = (Join-Path ([Environment]::GetFolderPath('LocalApplicationData')) 'ARETE-Research-signing'),
    [string]$BackupDirectory,
    [switch]$CheckOnly,
    [switch]$ConfigureGitHub,
    [switch]$Create,
    [switch]$AllowPortableTools,
    [switch]$PrepareToolsOnly,
    [Security.SecureString]$RecoveryPassphrase,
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
function Get-AreteTool([string]$Name) {
    $application = Get-Command $Name -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($application) { return $application.Source }
}

function Initialize-AreteTools([string[]]$Names, [string]$Directory) {
    $ProgressPreference = 'SilentlyContinue'
    $nativeArch = if ($env:PROCESSOR_ARCHITEW6432) { $env:PROCESSOR_ARCHITEW6432 } else { $env:PROCESSOR_ARCHITECTURE }
    if ($nativeArch -notin @('AMD64','ARM64')) { throw 'Переносимая настройка поддерживает Windows x64 и Windows 11 ARM64.' }
    $arm = $nativeArch -eq 'ARM64'
    $archives = @{
        pwsh = if ($arm) {
            @('https://github.com/PowerShell/PowerShell/releases/download/v7.4.22/PowerShell-7.4.22-win-arm64.zip', 'c01fdf605caa1598b30e881db25239446e78ec2376e9526b364a291deeb47c3f')
        } else {
            @('https://github.com/PowerShell/PowerShell/releases/download/v7.4.22/PowerShell-7.4.22-win-x64.zip', '5f89f51860a1a3b07937945663afd7cbd44387361ff9985f5758939cb9bd6359')
        }
        keytool = @('https://github.com/adoptium/temurin17-binaries/releases/download/jdk-17.0.21.1%2B2/OpenJDK17U-jre_x64_windows_hotspot_17.0.21.1_2.zip', '739d8f2fd286dc2736d55cc8c9260980baefd275ad48cda242335bb0f08e0795')
        gh = if ($arm) {
            @('https://github.com/cli/cli/releases/download/v2.107.0/gh_2.107.0_windows_arm64.zip', '1c5eb26bb083ac483871170dfeefb535803b69a327bbebee9b0baa0ca83b3a20')
        } else {
            @('https://github.com/cli/cli/releases/download/v2.107.0/gh_2.107.0_windows_amd64.zip', 'c3614688f33174151507c695fecdcf6cb66455106a6c6bcd765d6b1ef71c2135')
        }
    }
    $result = @{}
    [void][IO.Directory]::CreateDirectory($Directory)
    foreach ($name in $Names) {
        $archive = Join-Path $Directory "$name.zip"
        $destination = Join-Path $Directory $name
        $url, $digest = $archives[$name]
        Write-Host "Подготовка $name из официального архива..."
        $previousTls = [Net.ServicePointManager]::SecurityProtocol
        try {
            [Net.ServicePointManager]::SecurityProtocol = $previousTls -bor [Net.SecurityProtocolType]::Tls12
            Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $archive -TimeoutSec 180 -MaximumRedirection 5
        } finally { [Net.ServicePointManager]::SecurityProtocol = $previousTls }
        if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ine $digest) {
            throw "SHA-256 архива $name не совпал. Архив не будет распакован."
        }
        Expand-Archive -LiteralPath $archive -DestinationPath $destination
        $binary = @(Get-ChildItem -LiteralPath $destination -Recurse -File -Filter "$name.exe")
        if ($binary.Count -ne 1) { throw "Непредвиденная структура официального архива $name." }
        $result[$name] = $binary[0].FullName
        Remove-Item -LiteralPath $archive -Force
    }
    return $result
}

function Invoke-AreteGitHub($Arguments, [string]$Json) {
    if ($PSBoundParameters.ContainsKey('Json')) {
        $result = $Json | & gh @Arguments --input -
    } else {
        $result = & gh @Arguments
    }
    if ($LASTEXITCODE -ne 0) { throw 'GitHub не завершил запрос. Проверьте авторизацию и права владельца.' }
    return ($result -join [Environment]::NewLine)
}

function Select-BackupDirectory {
    if ($env:OS -eq 'Windows_NT' -and [Environment]::UserInteractive) {
        Add-Type -AssemblyName System.Windows.Forms
        $dialog = [Windows.Forms.FolderBrowserDialog]::new()
        try {
            $dialog.Description = 'Выберите папку для зашифрованной резервной копии ARETE'
            if ($dialog.ShowDialog() -ne [Windows.Forms.DialogResult]::OK) {
                throw 'Папка резервной копии не выбрана. Запустите настройку снова.'
            }
            return $dialog.SelectedPath
        } finally { $dialog.Dispose() }
    }
    return (Read-Host 'Укажите папку для зашифрованной резервной копии ARETE')
}

function Get-AretePublicTrust([string]$Commit) {
    $tree = Invoke-AreteGitHub @('api',"repos/Chartedkey/ARETE/git/trees/${Commit}?recursive=1") | ConvertFrom-Json
    if ($tree.truncated) { throw 'GitHub не вернул полное дерево для проверки публичного файла доверия.' }
    $entry = @($tree.tree | Where-Object path -CEQ 'android/research/app/release-trust/research-update-trust.json')
    if (!$entry.Count) { return }
    if ($entry.Count -ne 1 -or $entry[0].type -ne 'blob' -or $entry[0].mode -ne '100644') {
        throw 'Тип публичного файла доверия в GitHub не соответствует ожидаемому.'
    }
    $blob = Invoke-AreteGitHub @('api',"repos/Chartedkey/ARETE/git/blobs/$($entry[0].sha)") | ConvertFrom-Json
    if ($blob.encoding -ne 'base64' -or $blob.size -gt 2048) { throw 'Публичный файл доверия в GitHub имеет неверный формат.' }
    return ([Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($blob.content)) | ConvertFrom-Json)
}

function Get-AreteGitHubSetupState {
    $branch = 'feat/research-public-trust'
    $main = Invoke-AreteGitHub @('api','repos/Chartedkey/ARETE/branches/main') | ConvertFrom-Json
    if (!$main.protected) { throw 'Сначала защитите ветку main в GitHub.' }
    $state = @{ Main = $main.commit.sha; Branch = $branch; BranchCommit = $null; MainTrust = (Get-AretePublicTrust $main.commit.sha); DraftTrust = $null }
    if ($state.MainTrust) { return $state }
    $matches = Invoke-AreteGitHub @('api',"repos/Chartedkey/ARETE/git/matching-refs/heads/$branch") | ConvertFrom-Json
    $existing = @($matches | Where-Object ref -CEQ "refs/heads/$branch")
    if ($existing.Count) {
        $state.BranchCommit = $existing[0].object.sha
        $compare = Invoke-AreteGitHub @('api',"repos/Chartedkey/ARETE/compare/$($state.Main)...$($state.BranchCommit)") | ConvertFrom-Json
        $files = @($compare.files)
        $trustPath = 'android/research/app/release-trust/research-update-trust.json'
        if ($compare.ahead_by -eq 1 -and $files.Count -eq 1 -and $files[0].filename -ceq $trustPath -and $files[0].status -eq 'added') {
            $state.DraftTrust = Get-AretePublicTrust $state.BranchCommit
            if (!$state.DraftTrust) { throw 'Публичный файл в черновой ветке больше недоступен.' }
        } elseif ($compare.ahead_by -ne 0) {
            throw 'Ветка настройки уже содержит другие изменения. Она сохранена без изменений.'
        }
    }
    return $state
}

function Assert-AretePublicTrust($Actual, $Expected) {
    if ($Actual -and ($Actual.keyId -cne $Expected.keyId -or $Actual.metadataSpkiBase64 -cne $Expected.metadataSpkiBase64 -or
        $Actual.apkCertificateSha256 -cne $Expected.apkCertificateSha256 -or @($Actual.PSObject.Properties).Count -ne 3)) {
        throw 'Публичное доверие не совпадает с локальными ключами. Восстановите согласованную пару из резервной копии.'
    }
}

function New-AreteTrustDraft($Expected, [string]$ConfigPath) {
    $state = Get-AreteGitHubSetupState
    Assert-AretePublicTrust $state.MainTrust $Expected
    Assert-AretePublicTrust $state.DraftTrust $Expected
    if ($state.MainTrust) {
        Write-Output 'Публичная конфигурация доверия уже совпадает с main.'
        return
    }
    if (!$state.BranchCommit) {
        $ref = @{ ref = "refs/heads/$($state.Branch)"; sha = $state.Main } | ConvertTo-Json -Compress
        [void](Invoke-AreteGitHub @('api','--method','POST','repos/Chartedkey/ARETE/git/refs') -Json $ref)
    }
    if (!$state.DraftTrust) {
        $request = @{
            message = 'Configure public trust for ARETE Research'
            branch = $state.Branch
            content = [Convert]::ToBase64String([IO.File]::ReadAllBytes($ConfigPath))
        } | ConvertTo-Json -Compress
        [void](Invoke-AreteGitHub @('api','--method','PUT','repos/Chartedkey/ARETE/contents/android/research/app/release-trust/research-update-trust.json') -Json $request)
    }
    $final = Get-AreteGitHubSetupState
    if (!$final.DraftTrust -and !$final.MainTrust) { throw 'Не удалось подтвердить, что ветка содержит только публичный файл доверия.' }
    Assert-AretePublicTrust $final.DraftTrust $Expected
    Assert-AretePublicTrust $final.MainTrust $Expected
    if ($final.MainTrust) { return }
    $pulls = Invoke-AreteGitHub @('api',"repos/Chartedkey/ARETE/pulls?state=open&head=Chartedkey:$($state.Branch)&base=main") | ConvertFrom-Json
    if (!$pulls) {
        $request = @{
            title = 'Configure ARETE Research public trust'
            head = $state.Branch
            base = 'main'
            draft = $true
            body = 'Public certificate fingerprint and metadata verification key only. Owner review required before merge.'
        } | ConvertTo-Json -Compress
        $pulls = Invoke-AreteGitHub @('api','--method','POST','repos/Chartedkey/ARETE/pulls') -Json $request | ConvertFrom-Json
    }
    foreach ($pull in $pulls) {
        Write-Output "Проверьте PR с публичным файлом доверия: $($pull.html_url)"
    }
}

function Invoke-AreteSetup {
    if ($ConfigureGitHub) {
        & gh auth status --hostname github.com *> $null
        $login = $null
        if ($LASTEXITCODE -eq 0) {
            $login = Invoke-AreteGitHub @('api','user','--jq','.login')
            if ($login -ine 'Chartedkey') {
                & gh auth switch --hostname github.com --user Chartedkey *> $null
                if ($LASTEXITCODE -eq 0) { $login = Invoke-AreteGitHub @('api','user','--jq','.login') }
            }
        }
        if ($login -ine 'Chartedkey') {
            Write-Host 'Откройте показанный GitHub CLI адрес в браузере и подтвердите вход от имени Chartedkey.'
            $previousPrompt = $env:GH_PROMPT_DISABLED
            try {
                # The browser flow does not need a Git installation or a Git credential helper.
                $env:GH_PROMPT_DISABLED = '1'
                & gh auth login --hostname github.com --web --scopes repo
                if ($LASTEXITCODE -ne 0) { throw 'Авторизация GitHub не завершена.' }
            } finally { $env:GH_PROMPT_DISABLED = $previousPrompt }
            $login = Invoke-AreteGitHub @('api','user','--jq','.login')
            if ($login -ine 'Chartedkey') { throw 'GitHub CLI должен быть авторизован под владельцем Chartedkey.' }
        }
        $repoState = Get-AreteGitHubSetupState
        foreach ($environment in @('research-release','research-metadata-renewal')) {
            $rules = Invoke-AreteGitHub @('api','--paginate',"repos/Chartedkey/ARETE/environments/$environment/deployment-branch-policies",'--jq','.branch_policies[] | [.name,.type] | join(":")')
            if ($rules -cne 'main:branch') { throw "Окружение $environment должно допускать только защищённую ветку main." }
        }
    }
    if (!$BackupDirectory) { $BackupDirectory = Select-BackupDirectory }
    if (!$BackupDirectory) { throw 'Выберите папку для резервной копии.' }
    $keytool = Get-Command keytool -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if (!$keytool) { throw 'Не удалось найти keytool. Повторите запуск и разрешите подготовку переносимых утилит.' }
    $KeyDirectory = OutsideGit $KeyDirectory
    $BackupDirectory = OutsideGit $BackupDirectory
    $separator = [IO.Path]::DirectorySeparatorChar
    $keyPrefix = $KeyDirectory.TrimEnd($separator) + $separator
    $backupPrefix = $BackupDirectory.TrimEnd($separator) + $separator
    if ($keyPrefix.StartsWith($backupPrefix, [StringComparison]::OrdinalIgnoreCase) -or
        $backupPrefix.StartsWith($keyPrefix, [StringComparison]::OrdinalIgnoreCase)) {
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
        public static string[] DerivePasswords(string passphrase, byte[] salt) {
            if (salt.Length != 32) throw new CryptographicException("Invalid signing recovery salt.");
            var material = Rfc2898DeriveBytes.Pbkdf2(passphrase, salt, 600000, HashAlgorithmName.SHA256, 64);
            try {
                return new[] { Convert.ToBase64String(material, 0, 32), Convert.ToBase64String(material, 32, 32) };
            } finally { CryptographicOperations.ZeroMemory(material); }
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
    $saltPath = OutsideGit (Join-Path $KeyDirectory 'research-signing-kdf-v1.salt')
    $saltBackup = OutsideGit (Join-Path $BackupDirectory 'research-signing-kdf-v1.salt')
    $exists = Test-Path -LiteralPath $apk
    $hasSalt = Test-Path -LiteralPath $saltPath
    if (!$exists -and $ConfigureGitHub -and ($repoState.MainTrust -or $repoState.DraftTrust)) {
        throw 'В GitHub уже есть публичное доверие. Сначала восстановите соответствующие ключи из резервной копии.'
    }
    if ($exists -ne (Test-Path -LiteralPath $metadata)) { throw 'Восстановите отсутствующий ключ из резервной копии.' }
    if (!$exists) {
        if ($CheckOnly -or (Test-Path -LiteralPath $apkBackup) -or (Test-Path -LiteralPath $metadataBackup) -or
            (Test-Path -LiteralPath $configPath) -or (Test-Path -LiteralPath $saltBackup)) { throw 'Проверьте пути. При наличии предыдущей конфигурации восстановите её из копии.' }
        if (!$Create -and (Read-Host 'Для создания постоянных ключей введите СОЗДАТЬ') -cne 'СОЗДАТЬ') { return }
    }
    $newSalt = $false
    $salt = $null
    if (($hasSalt -or !$exists) -and !$ApkPassword -and !$MetadataPassword) {
        $newSalt = !$hasSalt
        $salt = if ($hasSalt) { [IO.File]::ReadAllBytes($saltPath) } else { [Security.Cryptography.RandomNumberGenerator]::GetBytes(32) }
        $confirmPhrase = $newSalt -and !$RecoveryPassphrase
        if (!$RecoveryPassphrase) { $RecoveryPassphrase = Read-Host 'Одна фраза восстановления, не короче 16 символов' -AsSecureString }
        $phrase = [Net.NetworkCredential]::new('', $RecoveryPassphrase).Password
        try {
            if ($phrase.Length -lt 16) { throw 'Фраза восстановления должна содержать не менее 16 символов.' }
            if ($confirmPhrase) {
                $confirmation = Read-Host 'Повторите фразу восстановления' -AsSecureString
                if ([Net.NetworkCredential]::new('', $confirmation).Password -cne $phrase) { throw 'Фразы восстановления не совпали.' }
            }
            $apkText, $metadataText = [AreteSigningKeys]::DerivePasswords($phrase, $salt)
        } finally { $phrase = $null }
    } else {
        if ($hasSalt -or $RecoveryPassphrase) {
            throw 'Для этого режима используйте существующую фразу восстановления и файл соли либо прежние два пароля.'
        }
        if (!$ApkPassword) { $ApkPassword = Read-Host 'Прежний пароль PKCS12' -AsSecureString }
        if (!$MetadataPassword) { $MetadataPassword = Read-Host 'Прежний пароль ключа метаданных' -AsSecureString }
        $apkText = [Net.NetworkCredential]::new('', $ApkPassword).Password
        $metadataText = [Net.NetworkCredential]::new('', $MetadataPassword).Password
        if ($apkText.Length -lt 12 -or $metadataText.Length -lt 12 -or $apkText -ceq $metadataText) {
            throw 'Нужны два разных пароля длиной не менее 12 символов.'
        }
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
            if ($LASTEXITCODE -ne 0) { throw 'keytool не создал PKCS12. Проверьте доступ на запись в локальную папку ключей.' }
            [AreteSigningKeys]::CreateMetadata($tempMetadata, $metadataText)
            [void][AreteSigningKeys]::ApkCertificate($tempApk, $apkText)
            [void][AreteSigningKeys]::MetadataPublic($tempMetadata, $metadataText)
            if ($newSalt) {
                $tempSalt = Join-Path $stage salt.bin
                [IO.File]::WriteAllBytes($tempSalt, $salt)
                [IO.File]::Move($tempSalt, $saltPath)
            }
            [IO.File]::Move($tempApk, $apk)
            [IO.File]::Move($tempMetadata, $metadata)
        }
        & $keytool.Source -list -storetype PKCS12 -keystore $apk -alias arete-research -storepass:env ARETE_SETUP_P12_PASSWORD *> $null
        if ($LASTEXITCODE -ne 0) { throw 'Не удалось прочитать alias arete-research в PKCS12.' }
        Remove-Item Env:ARETE_SETUP_P12_PASSWORD -ErrorAction SilentlyContinue
        $certificate = [AreteSigningKeys]::ApkCertificate($apk, $apkText)
        $spki = [AreteSigningKeys]::MetadataPublic($metadata, $metadataText)
        $apkPin = [AreteSigningKeys]::Pin($certificate)
        if (!$CheckOnly) {
            [void][IO.Directory]::CreateDirectory($BackupDirectory)
            if ($salt -and !(Test-Path -LiteralPath $saltBackup)) { [IO.File]::Copy($saltPath, $saltBackup, $false) }
            if (!(Test-Path -LiteralPath $apkBackup)) { [IO.File]::Copy($apk, $apkBackup, $false) }
            if (!(Test-Path -LiteralPath $metadataBackup)) { [IO.File]::Copy($metadata, $metadataBackup, $false) }
        }
        if ($salt -and ((Get-FileHash -LiteralPath $saltPath).Hash -cne (Get-FileHash -LiteralPath $saltBackup).Hash)) {
            throw 'Файл соли резервной копии относится к другой подписи.'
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
            $expected = Get-Content -LiteralPath $configPath -Raw | ConvertFrom-Json
            $repoState = Get-AreteGitHubSetupState
            Assert-AretePublicTrust $repoState.MainTrust $expected
            Assert-AretePublicTrust $repoState.DraftTrust $expected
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
            New-AreteTrustDraft $expected $configPath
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
}

if ($MyInvocation.InvocationName -eq '.') { return }

# Only an explicitly verified archive can provide an executable for this process.
$toolsDirectory = $null
$originalPath = $env:PATH
try {
    $modern = $PSVersionTable.PSVersion -ge [version]'7.4'
    $installedPwsh = $null
    if (!$modern -and !$PrepareToolsOnly) {
        $candidate = Get-AreteTool pwsh
        if ($candidate) {
            $version = & $candidate -NoLogo -NoProfile -NonInteractive -Command '$PSVersionTable.PSVersion.ToString()'
            if ($LASTEXITCODE -eq 0 -and ($version -as [version]) -ge [version]'7.4') { $installedPwsh = $candidate }
        }
        if ($ApkPassword -or $MetadataPassword -or $RecoveryPassphrase) {
            throw 'Защищённые параметры можно передавать только из уже запущенного PowerShell 7.'
        }
    }
    $needed = @()
    if ((!$modern -and !$installedPwsh) -or $PrepareToolsOnly) { $needed += 'pwsh' }
    if ($PrepareToolsOnly -or !(Get-AreteTool keytool)) { $needed += 'keytool' }
    if ($ConfigureGitHub -and ($PrepareToolsOnly -or !(Get-AreteTool gh))) { $needed += 'gh' }
    if ($needed.Count) {
        if ($env:OS -ne 'Windows_NT') { throw 'Автоматическая подготовка переносимых утилит доступна на Windows.' }
        if (!$AllowPortableTools) {
            Write-Host ('Нужны временные утилиты: ' + ($needed -join ', ') + '. Архивы будут получены из официальных релизов и проверены по SHA-256.')
            if ((Read-Host 'Разрешить скачивание? Введите ДА') -ine 'ДА') { return }
        }
        $toolsDirectory = Join-Path ([IO.Path]::GetTempPath()) ('arete-tools-' + [Guid]::NewGuid().ToString('N'))
        $prepared = Initialize-AreteTools $needed $toolsDirectory
        $folders = @($prepared.Values | ForEach-Object { Split-Path -Parent $_ })
        $env:PATH = (($folders + @($originalPath)) -join [IO.Path]::PathSeparator)
        if ($PrepareToolsOnly) {
            & $prepared.pwsh -NoLogo -NoProfile -NonInteractive -Command '$PSVersionTable.PSVersion.ToString()'
            if ($LASTEXITCODE -ne 0) { throw 'Не удалось запустить переносимый PowerShell.' }
            $probe = Start-Process -FilePath $prepared.keytool -ArgumentList '-help' -NoNewWindow -Wait -PassThru -RedirectStandardOutput (Join-Path $toolsDirectory 'keytool.out') -RedirectStandardError (Join-Path $toolsDirectory 'keytool.err')
            if ($probe.ExitCode -ne 0) { throw 'Не удалось запустить переносимый keytool.' }
            if ($ConfigureGitHub) {
                & $prepared.gh --version
                if ($LASTEXITCODE -ne 0) { throw 'Не удалось запустить переносимый GitHub CLI.' }
            }
            Write-Output 'Официальные архивы прошли проверку и запуск.'
            return
        }
        if ($prepared.ContainsKey('pwsh')) { $installedPwsh = $prepared.pwsh }
    }
    if (!$modern) {
        $forward = @('-NoLogo','-NoProfile','-STA','-File',$PSCommandPath,'-KeyDirectory',$KeyDirectory)
        if ($BackupDirectory) { $forward += @('-BackupDirectory',$BackupDirectory) }
        foreach ($flag in @('CheckOnly','ConfigureGitHub','Create','AllowPortableTools')) {
            if ($PSBoundParameters[$flag]) { $forward += "-$flag" }
        }
        & $installedPwsh @forward
        if ($LASTEXITCODE -ne 0) { throw 'Настройка завершилась с ошибкой. Проверьте сообщение выше.' }
        return
    }

    Invoke-AreteSetup
} finally {
    $env:PATH = $originalPath
    if ($toolsDirectory -and (Test-Path -LiteralPath $toolsDirectory)) {
        Remove-Item -LiteralPath $toolsDirectory -Recurse -Force
    }
}
