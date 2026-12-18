# Build a signed API 19 APK using the local Android SDK and JDK.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

function Invoke-HdxComicsTool {
    param(
        [string] $Tool,
        [string[]] $Arguments
    )

    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw ('{0} failed with exit code {1}.' -f (Split-Path -Leaf $Tool), $LASTEXITCODE)
    }
}

$jdk = if ($env:HDXCOMICS_JDK) { $env:HDXCOMICS_JDK } else { Join-Path $env:USERPROFILE 'Tools\android-build\jdk17' }
$sdk = if ($env:HDXCOMICS_SDK) { $env:HDXCOMICS_SDK } else { Join-Path $env:USERPROFILE 'Tools\android-build\sdk' }
$buildTools = Join-Path $sdk 'build-tools\34.0.0'
$sdkAndroidJar = Join-Path $sdk 'platforms\android-19\android.jar'
$aapt2 = Join-Path $buildTools 'aapt2.exe'
$d8 = Join-Path $buildTools 'd8.bat'
$lambdaStubs = Join-Path $buildTools 'core-lambda-stubs.jar'
$zipalign = Join-Path $buildTools 'zipalign.exe'
$apksigner = Join-Path $buildTools 'apksigner.bat'
$javac = Join-Path $jdk 'bin\javac.exe'
$jar = Join-Path $jdk 'bin\jar.exe'
$keytool = Join-Path $jdk 'bin\keytool.exe'
$manifest = Join-Path $PSScriptRoot 'AndroidManifest.xml'
$resources = Join-Path $PSScriptRoot 'res'
$source = Join-Path $PSScriptRoot 'src'

if (-not $env:HDXCOMICS_KEY_PASSWORD) { throw 'Set HDXCOMICS_KEY_PASSWORD in this shell before building.' }

foreach ($inputFile in @($sdkAndroidJar, $lambdaStubs, $aapt2, $d8, $zipalign, $apksigner, $javac, $jar, $keytool, $manifest)) {
    if (-not (Test-Path -LiteralPath $inputFile -PathType Leaf)) {
        throw "Required file is missing: $inputFile"
    }
}
foreach ($inputDir in @($resources, $source)) {
    if (-not (Test-Path -LiteralPath $inputDir -PathType Container)) {
        throw "Required directory is missing: $inputDir"
    }
}
$appSources = @(Get-ChildItem -LiteralPath $source -Recurse -File -Filter '*.java' |
    ForEach-Object { $_.FullName })
if ($appSources.Count -eq 0) {
    throw "No Java source files found in $source"
}

$runName = '{0:yyyyMMdd-HHmmss}-{1}' -f (Get-Date), ([Guid]::NewGuid().ToString('N').Substring(0, 8))
$stage = Join-Path $PSScriptRoot "build\$runName"
$gen = Join-Path $stage 'gen'
$classes = Join-Path $stage 'classes'
$dex = Join-Path $stage 'dex'
$temp = Join-Path $stage 'temp'
$out = Join-Path $PSScriptRoot 'out'
$keystoreDir = Join-Path $PSScriptRoot 'keystore'
foreach ($dir in @($gen, $classes, $dex, $temp, $out, $keystoreDir)) {
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
}

$compiled = Join-Path $stage 'compiled.zip'
$androidJar = $sdkAndroidJar
$rawApk = Join-Path $stage 'unaligned.apk'
$classJar = Join-Path $stage 'classes.jar'
$alignedApk = Join-Path $stage 'aligned.apk'
$signedApk = Join-Path $stage 'signed.apk'
$finalApk = Join-Path $out 'hdxcomics.apk'
$keystore = Join-Path $keystoreDir 'hdxcomics.p12'

$savedEnvironment = @{}
$buildEnvironment = @{
    JAVA_HOME = $jdk
    TEMP = $temp
    TMP = $temp
    JAVA_TOOL_OPTIONS = ('-XX:-UsePerfData -Djava.io.tmpdir="{0}"' -f $temp)
    JDK_JAVA_OPTIONS = $null
    _JAVA_OPTIONS = $null
}
foreach ($name in $buildEnvironment.Keys) {
    $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
}

try {
    foreach ($name in $buildEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $buildEnvironment[$name], 'Process')
    }

    Invoke-HdxComicsTool $aapt2 @('compile', '--dir', $resources, '-o', $compiled)
    Invoke-HdxComicsTool $aapt2 @('link', '-o', $rawApk, '--manifest', $manifest,
        '--min-sdk-version', '19', '--target-sdk-version', '19', '-I', $androidJar,
        '--java', $gen, $compiled)

    $generatedSources = @(Get-ChildItem -LiteralPath $gen -Recurse -File -Filter '*.java' |
        ForEach-Object { $_.FullName })
    # The SDK stubs are compile-only. D8 rewrites lambdas for Dalvik.
    $javacArguments = @('-J-Duser.language=en', '-encoding', 'UTF-8', '-source', '8', '-target', '8',
        '-bootclasspath', $androidJar, '-classpath', $lambdaStubs, '-d', $classes)
    Invoke-HdxComicsTool $javac ($javacArguments + $appSources + $generatedSources)
    Invoke-HdxComicsTool $jar @('--create', '--file', $classJar, '--no-manifest', '-C', $classes, '.')
    Invoke-HdxComicsTool $d8 @('--min-api', '19', '--lib', $androidJar, '--output', $dex, $classJar)
    if (-not (Test-Path -LiteralPath (Join-Path $dex 'classes.dex') -PathType Leaf)) {
        throw 'd8 did not produce classes.dex.'
    }
    Invoke-HdxComicsTool $jar @('--update', '--file', $rawApk, '-C', $dex, 'classes.dex')
    Invoke-HdxComicsTool $zipalign @('4', $rawApk, $alignedApk)

    if (-not (Test-Path -LiteralPath $keystore -PathType Leaf)) {
        $newKey = Join-Path $stage 'new-key.p12'
        Invoke-HdxComicsTool $keytool @('-genkeypair', '-keystore', $newKey, '-storetype', 'PKCS12',
            '-alias', 'hdxcomics', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000',
            '-dname', 'CN=HDX Comics', '-storepass:env', 'HDXCOMICS_KEY_PASSWORD', '-keypass:env', 'HDXCOMICS_KEY_PASSWORD', '-noprompt')
        [IO.File]::Move($newKey, $keystore)
    }
    Invoke-HdxComicsTool $apksigner @('sign', '--ks', $keystore, '--ks-key-alias', 'hdxcomics',
        '--ks-pass', 'env:HDXCOMICS_KEY_PASSWORD', '--key-pass', 'env:HDXCOMICS_KEY_PASSWORD', '--min-sdk-version', '19',
        '--v1-signing-enabled', 'true', '--v2-signing-enabled', 'true',
        '--v3-signing-enabled', 'false', '--v4-signing-enabled', 'false',
        '--out', $signedApk, $alignedApk)
    Invoke-HdxComicsTool $zipalign @('-c', '4', $signedApk)
    Invoke-HdxComicsTool $apksigner @('verify', '--verbose', '--min-sdk-version', '19', $signedApk)

    if (Test-Path -LiteralPath $finalApk -PathType Leaf) {
        $previousApk = Join-Path $stage 'previous.apk'
        [IO.File]::Replace($signedApk, $finalApk, $previousApk)
        Write-Host "Previous APK: $previousApk"
    } else {
        [IO.File]::Move($signedApk, $finalApk)
    }
    $result = Get-Item -LiteralPath $finalApk
    Write-Host ('APK: {0} ({1} bytes)' -f $result.FullName, $result.Length)
} finally {
    foreach ($name in $savedEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process')
    }
}
