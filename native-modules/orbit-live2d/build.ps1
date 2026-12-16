# Build outside the Android tree using Cubism SDK for Native and Framework 5-r.5.
param(
    [Parameter(Mandatory = $true)][string]$Key,
    [string]$Root = (Join-Path $PSScriptRoot '..\..\..\orbit-modules-build'),
    [string]$Core = (Join-Path $Root 'CubismSdkForNative-5-r.5\Core'),
    [string]$Framework = (Join-Path $Root 'CubismNativeFramework'),
    [string]$Out = (Join-Path $Root 'out'),
    [string]$Ndk = 'C:\AndroidSdk\ndk\27.0.12077973',
    [string]$CMake = 'C:\AndroidSdk\cmake\3.31.6',
    [ValidateSet('arm64-v8a','x86_64')][string[]]$Abi = @('arm64-v8a','x86_64')
)
$ErrorActionPreference = 'Stop'
New-Item -ItemType Directory -Force $Out | Out-Null
$assets = @('--asset', "$Core\LICENSE.md=assets/Core-LICENSE.md",
            '--asset', "$Framework\LICENSE.md=assets/Framework-LICENSE.md")
Get-ChildItem "$Framework\src\Rendering\OpenGL\Shaders\StandardES" -File |
    Where-Object { $_.Extension -in '.frag','.vert' } |
    ForEach-Object { $assets += @('--asset', "$($_.FullName)=assets/$($_.Name)") }

foreach ($arch in $Abi) {
    $build = Join-Path $Root "live2d\$arch"
    & "$CMake\bin\cmake.exe" -G Ninja -S $PSScriptRoot -B $build `
        "-DCMAKE_MAKE_PROGRAM=$CMake\bin\ninja.exe" "-DCMAKE_TOOLCHAIN_FILE=$Ndk\build\cmake\android.toolchain.cmake" `
        "-DCORE:PATH=$Core" "-DFRAMEWORK:PATH=$Framework" "-DANDROID_ABI=$arch" `
        -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release
    if ($LASTEXITCODE) { throw 'CMake configuration failed' }
    & "$CMake\bin\cmake.exe" --build $build --parallel 6
    if ($LASTEXITCODE) { throw 'Live2D build failed' }
    python "$PSScriptRoot\..\pack_module.py" --id orbit.live2d --title 'Orbit Live2D' `
        --version 5-r.5-1 --version-code 1 --abi $arch --key $Key --key-id orbit-2026 `
        --license 'Live2D Proprietary Software License / Live2D Open Software License' `
        --out "$Out\orbit.live2d-$arch.orbitmod" `
        --lib "$Core\dll\android\$arch\libLive2DCubismCore.so" --lib "$build\liborbit_live2d.so" @assets
    if ($LASTEXITCODE) { throw 'Packing Live2D failed' }
}
