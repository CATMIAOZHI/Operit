<#
.SYNOPSIS
  Run the repository Gradle wrapper on Windows with JDK 25, a full log file and hard time limits.

.EXAMPLE
  .\tools\gradle.ps1 :app:compileDebugKotlin
  .\tools\gradle.ps1 -TimeoutMinutes 10 :app:testDebugUnitTest --tests "*Compaction*"
  .\tools\gradle.ps1 -TimeoutMinutes 60 :app:assembleDebug
  .\tools\gradle.ps1 -Stop

.NOTES
  Gradle is started through gradle-wrapper.jar directly, so arguments reach Gradle verbatim
  (no cmd.exe parsing of &, %, ^ or quotes). JDK selection: the ignored .gradle-local\java-home.txt
  wins, then JAVA_HOME if it is JDK 25, then the newest JDK 25 under Program Files. The chosen JDK
  is passed to Gradle as JAVA_HOME; the calling shell's JAVA_HOME is left unchanged.

  Full output goes to build\gradle-logs\ (kept 7 days); only the tail is printed, and standard
  error goes to <log>.err. The run is stopped with exit code 124 when it exceeds -TimeoutMinutes.
  -IdleMinutes is off by default; when set, the run also stops after that many minutes in which
  the log did not grow and Java and native build tools on this machine used no CPU (a heuristic:
  other builds on the machine count as activity). Stopping the client makes the Gradle daemon
  cancel the build. JAVA_OPTS and GRADLE_OPTS are passed to the wrapper JVM like gradlew.bat does.

  The daemon stays warm between runs. -Stop asks this Gradle version's daemons to stop (other
  checkouts on the same Gradle version share them) and lists any Gradle or Kotlin JVM still alive;
  add -Force to end those as well once you know nothing else is building.
#>
[CmdletBinding(PositionalBinding = $false)]
param(
    [int]$TimeoutMinutes = 10,
    [int]$IdleMinutes = 0,
    [int]$TailLines = 60,
    [string]$Log,
    [switch]$Stop,
    [switch]$Force,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$Tasks
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
$wrapperJar = Join-Path $repoRoot 'gradle\wrapper\gradle-wrapper.jar'

function Get-JavaMajor([string]$javaHome) {
    if (-not $javaHome) { return 0 }
    $release = Join-Path $javaHome 'release'
    if (-not (Test-Path -LiteralPath $release)) { return 0 }
    $line = Select-String -LiteralPath $release -Pattern '^JAVA_VERSION="(\d+)' | Select-Object -First 1
    if ($line) { return [int]$line.Matches[0].Groups[1].Value }
    return 0
}

function Resolve-JavaHome {
    $pinned = Join-Path $repoRoot '.gradle-local\java-home.txt'
    if (Test-Path -LiteralPath $pinned) {
        $pinnedHome = (Get-Content -LiteralPath $pinned -TotalCount 1).Trim().Trim('"')
        if (Test-Path -LiteralPath (Join-Path $pinnedHome 'bin\java.exe')) { return $pinnedHome }
        throw "JDK in $pinned does not exist: $pinnedHome"
    }
    if ((Get-JavaMajor $env:JAVA_HOME) -eq 25) { return $env:JAVA_HOME }
    $candidates = foreach ($parent in @("$env:ProgramFiles\Eclipse Adoptium", "$env:ProgramFiles\Java", "$env:ProgramFiles\Microsoft")) {
        if (Test-Path -LiteralPath $parent) { Get-ChildItem -LiteralPath $parent -Directory -Filter 'jdk-25*' }
    }
    $jdk = $candidates | Sort-Object Name -Descending | Select-Object -First 1
    if (-not $jdk) { throw 'JDK 25 not found. Install it, set JAVA_HOME to it, or write its path to .gradle-local\java-home.txt.' }
    return $jdk.FullName
}

# Quote one argument for CreateProcess/MSVCRT parsing, which is how java.exe reads its command line.
function ConvertTo-ProcessArgument([string]$value) {
    # Quote wildcards too: the Windows java launcher expands unquoted * and ? against the current directory.
    if ($value -and $value -notmatch '[\s"*?]') { return $value }
    $builder = [System.Text.StringBuilder]::new('"')
    $slashes = 0
    foreach ($ch in $value.ToCharArray()) {
        if ($ch -eq '\') { $slashes++; continue }
        if ($ch -eq '"') { [void]$builder.Append('\' * (2 * $slashes + 1)).Append('"') }
        else { [void]$builder.Append('\' * $slashes).Append($ch) }
        $slashes = 0
    }
    [void]$builder.Append('\' * (2 * $slashes)).Append('"')
    return $builder.ToString()
}

function Invoke-Wrapper([string[]]$arguments, [string]$stdout, [string]$stderr) {
    $java = Join-Path $script:javaHome 'bin\java.exe'
    $head = @('-Xmx64m', '-Xms64m') | ForEach-Object { ConvertTo-ProcessArgument $_ }
    # Like gradlew.bat, JAVA_OPTS and GRADLE_OPTS are already command-line text and go in unchanged.
    $opts = @($env:JAVA_OPTS, $env:GRADLE_OPTS) | Where-Object { $_ }
    $tail = @('-Dorg.gradle.appname=gradlew', '-classpath', $wrapperJar, 'org.gradle.wrapper.GradleWrapperMain') +
        $arguments | ForEach-Object { ConvertTo-ProcessArgument $_ }
    $line = (@($head) + @($opts) + @($tail)) -join ' '
    # The child copies the environment when it starts, so JAVA_HOME is set only around the launch.
    $savedJavaHome = $env:JAVA_HOME
    $env:JAVA_HOME = $script:javaHome
    try {
        $process = Start-Process -FilePath $java -ArgumentList $line -WorkingDirectory $repoRoot -NoNewWindow -PassThru `
            -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    } finally {
        $env:JAVA_HOME = $savedJavaHome
    }
    $null = $process.Handle  # Keeps the exit code readable after the process ends.
    return $process
}

# Gradle, Kotlin and the native toolchain it drives (CMake, Ninja, Clang, the linker, AAPT2).
$buildProcessNames = 'java', 'cmake', 'ninja', 'clang', 'clang++', 'ld', 'ld.lld', 'lld', 'ccache', 'aapt2'

function Get-BuildCpuSeconds {
    $total = 0.0
    foreach ($p in Get-Process -Name $buildProcessNames -ErrorAction SilentlyContinue) { try { $total += $p.TotalProcessorTime.TotalSeconds } catch {} }
    return $total
}

$script:javaHome = Resolve-JavaHome

$logDir = Join-Path $repoRoot 'build\gradle-logs'
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
Get-ChildItem -LiteralPath $logDir -File -Filter 'gradle-*.log*' -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -match '^gradle-\d{8}-\d{6}-\d{3}-\d+\.log(\.err)?$' -and $_.LastWriteTime -lt (Get-Date).AddDays(-7) } | Remove-Item -ErrorAction SilentlyContinue

if ($Stop) {
    $scratch = Join-Path $logDir ("stop-{0}.log" -f $PID)
    $process = Invoke-Wrapper @('--stop', '--console=plain') $scratch "$scratch.err"
    $stopCode = 0
    if (-not $process.WaitForExit(120000)) {
        & taskkill.exe /PID $process.Id /T /F | Out-Null
        Write-Host 'gradle --stop did not finish within 2 minutes.'
        $stopCode = 124
    } elseif ($process.ExitCode -ne 0) { $stopCode = $process.ExitCode }
    Get-Content -LiteralPath $scratch, "$scratch.err" -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath $scratch, "$scratch.err" -ErrorAction SilentlyContinue
    $leftovers = @(Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
        Where-Object { $_.CommandLine -match 'GradleDaemon|GradleWorkerMain|KotlinCompileDaemon|GradleWrapperMain' })
    foreach ($p in $leftovers) {
        $kind = [regex]::Match($p.CommandLine, 'GradleDaemon|GradleWorkerMain|KotlinCompileDaemon|GradleWrapperMain').Value
        if ($Force) { Write-Host "Stopping $kind JVM $($p.ProcessId)"; Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue }
        else { Write-Host "Still running: $kind JVM $($p.ProcessId) (add -Force to end it if nothing else is building)" }
    }
    exit $stopCode
}
if (-not $Tasks) { throw 'Name at least one Gradle task, or pass -Stop.' }

if ($Log) {
    $Log = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Log)
} else {
    $Log = Join-Path $logDir ("gradle-{0:yyyyMMdd-HHmmss-fff}-{1}.log" -f (Get-Date), $PID)
}
$errLog = "$Log.err"
Write-Host "Gradle: $($Tasks -join ' ')"
Write-Host "Log:    $Log"

$process = Invoke-Wrapper ($Tasks + '--console=plain') $Log $errLog
# Stopwatch time is monotonic, so changing the system clock cannot stretch the limits.
$clock = [System.Diagnostics.Stopwatch]::StartNew()
$lastActivity = 0.0
$lastSize = -1
$lastCpu = if ($IdleMinutes -gt 0) { Get-BuildCpuSeconds } else { 0 }
$reason = $null

while (-not $process.WaitForExit(5000)) {
    $now = $clock.Elapsed.TotalMinutes
    if ($now -ge $TimeoutMinutes) { $reason = "hit the $TimeoutMinutes-minute limit"; break }
    if ($IdleMinutes -le 0) { continue }
    $size = 0
    foreach ($file in $Log, $errLog) { if (Test-Path -LiteralPath $file) { $size += (Get-Item -LiteralPath $file).Length } }
    $cpu = Get-BuildCpuSeconds
    if ($size -ne $lastSize -or ($cpu - $lastCpu) -gt 1) { $lastActivity = $now }
    $lastSize = $size
    $lastCpu = $cpu
    if ($now - $lastActivity -ge $IdleMinutes) { $reason = "showed no log output or build CPU use for $IdleMinutes minutes"; break }
}

if ($reason) {
    Write-Host "Stopping Gradle: it $reason."
    & taskkill.exe /PID $process.Id /T /F | Out-Null
    if (-not $process.WaitForExit(30000)) { Write-Host "The Gradle client $($process.Id) did not exit within 30 s." }
}

# Let redirected output settle before reading the tail (stable size twice, at most 2 s).
$settled = -1; $stable = 0
for ($i = 0; $i -lt 10 -and $stable -lt 2; $i++) {
    $size = 0
    foreach ($file in $Log, $errLog) { if (Test-Path -LiteralPath $file) { $size += (Get-Item -LiteralPath $file).Length } }
    if ($size -eq $settled) { $stable++ } else { $stable = 0; $settled = $size }
    Start-Sleep -Milliseconds 200
}
if (Test-Path -LiteralPath $Log) { Get-Content -LiteralPath $Log -Tail $TailLines }
$errTail = if (Test-Path -LiteralPath $errLog) { @(Get-Content -LiteralPath $errLog -Tail $TailLines) } else { @() }
if (($errTail -join '').Trim()) {
    Write-Host "--- stderr ($errLog) ---"
    $errTail
}
if ($reason) { exit 124 }
exit $process.ExitCode
