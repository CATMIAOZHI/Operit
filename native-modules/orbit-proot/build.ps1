# Builds the terminal's PRoot with Orbit's network guard (--orbit-net) and puts it in the
# terminal module as liboperit_proot_net.so / liboperit_loader_net.so (arm64-v8a).
#
# PRoot is GPL-2.0-or-later: its source is termux/proot at the pinned commit below with
# orbit-net.patch applied (this folder); talloc (LGPL-3.0-or-later) is linked in statically.
#
#   ./build.ps1
param(
    [string]$Ndk = 'C:\AndroidSdk\ndk\27.0.12077973',
    [string]$CMakeBin = 'C:\AndroidSdk\cmake\3.31.6\bin',
    [string]$Work = (Join-Path $PSScriptRoot '..\..\..\orbit-modules-build')
)
$ErrorActionPreference = 'Stop'

$ProotCommit = '313522956f1b189a231ae26e06b345c323eb8f44'
$Talloc = 'talloc-2.4.3'
$TallocSha256 = 'dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd'

New-Item -ItemType Directory -Force $Work | Out-Null
$src = Join-Path $Work 'proot-src'
if (-not (Test-Path $src)) {
    git clone https://github.com/termux/proot.git $src
}
git -C $src fetch --quiet origin
git -C $src checkout --quiet --force $ProotCommit
git -C $src clean -fdq src
git -C $src apply --whitespace=nowarn (Join-Path $PSScriptRoot 'orbit-net.patch')

$tallocDir = Join-Path $Work $Talloc
if (-not (Test-Path $tallocDir)) {
    $archive = Join-Path $Work "$Talloc.tar.gz"
    if (-not (Test-Path $archive)) {
        curl.exe -sSL -o $archive "https://www.samba.org/ftp/talloc/$Talloc.tar.gz"
    }
    if ($TallocSha256 -and (Get-FileHash $archive -Algorithm SHA256).Hash.ToLower() -ne $TallocSha256) {
        throw "$Talloc.tar.gz does not match its pinned hash"
    }
    tar -xzf $archive -C $Work
}

$build = Join-Path $Work 'proot-build\arm64'
& "$CMakeBin\cmake.exe" -G Ninja -S $PSScriptRoot -B $build "-DCMAKE_MAKE_PROGRAM=$CMakeBin\ninja.exe" `
    "-DCMAKE_TOOLCHAIN_FILE=$Ndk\build\cmake\android.toolchain.cmake" `
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 -DCMAKE_BUILD_TYPE=Release `
    "-DPROOT_SRC=$src" "-DTALLOC_SRC=$tallocDir"
if ($LASTEXITCODE -ne 0) { throw 'cmake configure failed' }
& "$CMakeBin\cmake.exe" --build $build
if ($LASTEXITCODE -ne 0) { throw 'cmake build failed' }

$strip = "$Ndk\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe"
$jni = Join-Path $PSScriptRoot '..\..\terminal\src\main\jniLibs\arm64-v8a'
Copy-Item (Join-Path $build 'liboperit_proot.so') (Join-Path $jni 'liboperit_proot_net.so') -Force
Copy-Item (Join-Path $build 'liboperit_loader.so') (Join-Path $jni 'liboperit_loader_net.so') -Force
& $strip --strip-unneeded (Join-Path $jni 'liboperit_proot_net.so')
& $strip (Join-Path $jni 'liboperit_loader_net.so')
Write-Host "Built into $jni"
