param(
    [string]$SdkDir = $env:ANDROID_HOME,
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$Keystore = "",
    [string]$KeystorePass = "android",
    [string]$KeyAlias = "debug",
    [string]$KeyPass = "android",
    [string]$OutApk = ""
)

$ErrorActionPreference = "Stop"

if (-not $SdkDir -or -not (Test-Path $SdkDir)) {
    foreach ($cand in @($env:ANDROID_SDK_ROOT, "$env:LOCALAPPDATA\Android\Sdk", "C:\Android\Sdk")) {
        if ($cand -and (Test-Path $cand)) { $SdkDir = $cand; break }
    }
}
if (-not $SdkDir -or -not (Test-Path $SdkDir)) {
    throw "Android SDK not found. Pass -SdkDir or set ANDROID_HOME."
}

if (-not $JavaHome -or -not (Test-Path "$JavaHome\bin\javac.exe")) {
    foreach ($cand in @("C:\Program Files\Android\Android Studio\jbr", $env:JDK_HOME)) {
        if ($cand -and (Test-Path "$cand\bin\javac.exe")) { $JavaHome = $cand; break }
    }
}
if (-not $JavaHome -or -not (Test-Path "$JavaHome\bin\javac.exe")) {
    throw "JDK not found. Pass -JavaHome or set JAVA_HOME."
}

$env:JAVA_HOME = $JavaHome
$env:PATH = "$JavaHome\bin;$env:PATH"

$btDir = Get-ChildItem "$SdkDir\build-tools" -Directory | Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
$platDir = Get-ChildItem "$SdkDir\platforms" -Directory | Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
$androidJar = "$platDir\android.jar"

$proj = Split-Path -Parent $MyInvocation.MyCommand.Path
$build = "$proj\build"
if (Test-Path $build) { Remove-Item -Recurse -Force $build }
New-Item -ItemType Directory -Force -Path "$build\stubs", "$build\classes", "$build\dex", "$build\res_compiled", "$build\out" | Out-Null

Write-Host "[1/6] Compiling Xposed & libxposed compile-only stubs..."
$stubFiles = Get-ChildItem -Path "$proj\stubs" -Recurse -Filter "*.java" | Select-Object -ExpandProperty FullName
& "$JavaHome\bin\javac.exe" -source 11 -target 11 -cp $androidJar -d "$build\stubs" $stubFiles
if ($LASTEXITCODE -ne 0) { throw "javac stubs failed" }

Write-Host "[2/6] Compiling module sources..."
$srcFiles = Get-ChildItem -Path "$proj\src" -Recurse -Filter "*.java" | Select-Object -ExpandProperty FullName
& "$JavaHome\bin\javac.exe" -source 11 -target 11 -cp "$androidJar;$build\stubs" -d "$build\classes" $srcFiles
if ($LASTEXITCODE -ne 0) { throw "javac sources failed" }

Write-Host "[3/6] Building DEX via d8..."
$classFiles = Get-ChildItem -Path "$build\classes" -Recurse -Filter "*.class" | Select-Object -ExpandProperty FullName
& "$btDir\d8.bat" --release --min-api 28 --lib $androidJar --output "$build\dex" $classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[4/6] Linking resources via aapt2..."
& "$btDir\aapt2.exe" compile --dir "$proj\res" -o "$build\res_compiled\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
& "$btDir\aapt2.exe" link -o "$build\out\unsigned.apk" -I $androidJar --manifest "$proj\AndroidManifest.xml" "$build\res_compiled\res.zip" -A "$proj\assets" --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[5/6] Packaging classes.dex, META-INF/xposed/* & zipalign..."
Copy-Item -Force "$build\out\unsigned.apk" "$build\out\with_dex.apk"
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$build\out\with_dex.apk", [System.IO.Compression.ZipArchiveMode]::Update)
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$build\dex\classes.dex", "classes.dex", [System.IO.Compression.CompressionLevel]::NoCompression) | Out-Null
if (Test-Path "$proj\meta\xposed") {
    Get-ChildItem -Path "$proj\meta\xposed" -File | ForEach-Object {
        $entryName = "META-INF/xposed/" + $_.Name
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $_.FullName, $entryName, [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
}
$zip.Dispose()

& "$btDir\zipalign.exe" -f -p 4 "$build\out\with_dex.apk" "$build\out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[6/6] Signing APK..."
if (-not $Keystore) {
    $Keystore = "$build\debug.keystore"
}
if (-not (Test-Path $Keystore)) {
    cmd /c "`"$JavaHome\bin\keytool.exe`" -genkeypair -keystore `"$Keystore`" -storepass `"$KeystorePass`" -alias `"$KeyAlias`" -keypass `"$KeyPass`" -keyalg RSA -keysize 2048 -validity 10000 -dname `"CN=GeminiFontCache,O=LikeZHY,C=CN`" 2>nul"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}
if (-not $OutApk) {
    $OutApk = "$build\out\GeminiFontCache.apk"
}
$outDir = Split-Path -Parent $OutApk
if ($outDir -and -not (Test-Path $outDir)) { New-Item -ItemType Directory -Force -Path $outDir | Out-Null }

& "$btDir\apksigner.bat" sign --ks $Keystore --ks-pass "pass:$KeystorePass" --key-pass "pass:$KeyPass" --out $OutApk "$build\out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }
& "$btDir\apksigner.bat" verify $OutApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

$hash = (Get-FileHash -Algorithm SHA256 $OutApk).Hash.ToLower()
Write-Host "Built: $OutApk ($((Get-Item $OutApk).Length) bytes)"
Write-Host "SHA256: $hash"
