# Builds the Orbit Proxy module (orbit.proxy) for one ABI.
#
# Concord's Android library comes from FlClash's release APK of the pinned version (both GPL-3.0;
# Concord's source: https://github.com/concord-net/concord, FlClash's: https://github.com/concord-net/FlClash),
# checked against its pinned hash; the bridge library is built here with the NDK.
# The GeoIP and GeoSite data FlClash ships come from the same APK, so rules by country work without
# Concord first downloading them from GitHub (which times out where GitHub is out of reach).
#
#   ./build.ps1 -Key $env:USERPROFILE\.orbit-module-signing\orbit-2026.pem -Out <dir>
param(
    [Parameter(Mandatory = $true)][string]$Key,
    [Parameter(Mandatory = $true)][string]$Out,
    [string]$Abi = 'arm64-v8a',
    [string]$Ndk = 'C:\AndroidSdk\ndk\27.0.12077973',
    [string]$Work = (Join-Path $PSScriptRoot '..\..\..\orbit-modules-build\proxy')
)
$ErrorActionPreference = 'Stop'

$FlClashVersion = '0.9.6'
$ModuleVersion = "$FlClashVersion-2"
$VersionCode = 2
$Apk = @{
    'arm64-v8a' = @{ Name = 'arm64'; Sha256 = $null; Clang = 'aarch64-linux-android26-clang.cmd' }
    'armeabi-v7a' = @{ Name = 'armv7'; Sha256 = $null; Clang = 'armv7a-linux-androideabi26-clang.cmd' }
    'x86_64' = @{ Name = 'amd64'; Sha256 = $null; Clang = 'x86_64-linux-android26-clang.cmd' }
}[$Abi]
if ($null -eq $Apk) { throw "Unsupported ABI $Abi" }
# The libconcord.so of FlClash v0.9.6, by ABI.
$ConcordSha256 = @{
    'arm64-v8a' = '209f986a03dd5c9f746ddaaaba6807df35b19a3b3e877ea61b24313ddcdb3937'
    'x86_64' = '5ebc318e9d740dbd1f3da9b0e78bbc279a4ad8f382039d2146a5e6c005fcddd9'
}[$Abi]
# FlClash v0.9.6's geo data, the same in every ABI's APK.
$GeoSha256 = @{
    'GEOIP.metadb' = '7722ab3c5518a27de61f4d444528dbdf3d6067d1614b6c84c66b732fbf9021d7'
    'GEOSITE.dat' = 'f402a9bbbb6de7a1dc3db1fd60f3b78f5f15e974f1d64085ff9e88ac93b98a68'
}

New-Item -ItemType Directory -Force $Work, $Out | Out-Null
$apkFile = Join-Path $Work "FlClash-$FlClashVersion-android-$($Apk.Name).apk"
if (-not (Test-Path $apkFile)) {
    curl.exe -sSL -o $apkFile "https://github.com/concord-net/FlClash/releases/download/v$FlClashVersion/FlClash-$FlClashVersion-android-$($Apk.Name).apk"
}
$concord = Join-Path $Work "libconcord-$Abi.so"
python -c "import zipfile,sys;z=zipfile.ZipFile(sys.argv[1]);open(sys.argv[2],'wb').write(z.read('lib/'+sys.argv[3]+'/libconcord.so'))" $apkFile $concord $Abi
$hash = (Get-FileHash $concord -Algorithm SHA256).Hash.ToLower()
if ($ConcordSha256 -and $hash -ne $ConcordSha256) { throw "libconcord.so hash $hash is not the pinned $ConcordSha256" }

$geoArgs = @()
foreach ($name in $GeoSha256.Keys) {
    $geo = Join-Path $Work $name
    python -c "import zipfile,sys;z=zipfile.ZipFile(sys.argv[1]);open(sys.argv[2],'wb').write(z.read('assets/flutter_assets/assets/data/'+sys.argv[3]))" $apkFile $geo $name
    if ($LASTEXITCODE -ne 0) { throw "Reading $name from the APK failed" }
    $geoHash = (Get-FileHash $geo -Algorithm SHA256).Hash.ToLower()
    if ($geoHash -ne $GeoSha256[$name]) { throw "$name hash $geoHash is not the pinned $($GeoSha256[$name])" }
    $geoArgs += @('--asset', "$geo=assets/geo/$name")
}

$bin = Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin'
$staging = Join-Path $Work $Abi
New-Item -ItemType Directory -Force $staging | Out-Null
Copy-Item $concord (Join-Path $staging 'libconcord.so') -Force
$bridge = Join-Path $staging 'liborbit_concord_jni.so'
& (Join-Path $bin $Apk.Clang) -shared -fPIC -O2 -Wall -Werror -fvisibility=hidden `
    '-Wl,-z,max-page-size=16384' '-Wl,--build-id=none' -s `
    -o $bridge (Join-Path $PSScriptRoot 'jni\orbit_concord_jni.c') -llog -ldl
if ($LASTEXITCODE -ne 0) { throw 'Building the bridge failed' }

python (Join-Path $PSScriptRoot '..\pack_module.py') --id orbit.proxy --title 'Orbit Proxy' `
    --version $ModuleVersion --version-code $VersionCode --abi $Abi --key $Key --license 'GPL-3.0-or-later' `
    --out (Join-Path $Out "orbit.proxy-$Abi.orbitmod") `
    --lib (Join-Path $staging 'libconcord.so') --lib $bridge @geoArgs
if ($LASTEXITCODE -ne 0) { throw 'Packing failed' }
