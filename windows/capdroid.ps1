# capdroid on Windows: one command, everything else is automatic.
#
#   .\capdroid.ps1 doctor
#   .\capdroid.ps1 run C:\path\to\app.apk --headless
#   .\capdroid.ps1 audit C:\path\to\app.apk
#
# apksim (capdroid's runtime) has no native Windows build, so capdroid runs
# inside WSL2 (Linux x86_64). This script, idempotently and without asking:
#   1. checks WSL2 and an Ubuntu distro, installing them if missing
#      (first-time WSL install may need a reboot; run this again afterwards)
#   2. installs Python 3, git and Google's Android CLI inside the distro
#   3. clones/updates capdroid inside the distro (Linux filesystem, not /mnt)
#   4. translates Windows file paths in the arguments and runs capdroid there
#
# Overrides: $env:CAPDROID_DISTRO (default Ubuntu), $env:CAPDROID_REPO,
#            $env:CAPDROID_BRANCH (default feat/wsl2-headless)
param([Parameter(ValueFromRemainingArguments = $true)][string[]]$CapArgs)

$ErrorActionPreference = 'Stop'
$Distro = if ($env:CAPDROID_DISTRO) { $env:CAPDROID_DISTRO } else { 'Ubuntu' }
$Repo   = if ($env:CAPDROID_REPO)   { $env:CAPDROID_REPO }   else { 'https://github.com/cybernhl/capdroid.git' }
$Branch = if ($env:CAPDROID_BRANCH) { $env:CAPDROID_BRANCH } else { 'feat/wsl2-headless' }
if (-not $CapArgs -or $CapArgs.Count -eq 0) { $CapArgs = @('doctor') }

function Invoke-Wsl([string]$Script, [switch]$Root) {
    # Send the script base64-encoded: passing it as a plain argument lets
    # Windows command-line parsing eat the quotes and break the bash syntax.
    $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes(($Script -replace "`r", '')))
    $wslArgs = @('-d', $Distro)
    if ($Root) { $wslArgs += @('-u', 'root') }
    $wslArgs += @('--', 'bash', '-lc', "echo $b64 | base64 -d | bash")
    & wsl.exe @wslArgs
    return $LASTEXITCODE
}

# 1. WSL2 + distro -----------------------------------------------------------
$distros = (& wsl.exe -l -q 2>$null) -replace "`0", '' | ForEach-Object { $_.Trim() } | Where-Object { $_ }
if ($LASTEXITCODE -ne 0 -or -not $distros) {
    Write-Host 'capdroid: installing WSL2 + Ubuntu (one time; a reboot may be asked)...'
    & wsl.exe --install -d $Distro
    Write-Host 'capdroid: if Windows asked for a reboot, reboot and run this again.'
    exit 1
}
if ($distros -notcontains $Distro) {
    # Reuse an existing Ubuntu-family distro (Ubuntu-20.04, Ubuntu-22.04, ...)
    # instead of installing a second one next to it.
    $existing = $distros | Where-Object { $_ -like 'Ubuntu*' } | Select-Object -First 1
    if ($existing -and -not $env:CAPDROID_DISTRO) {
        Write-Host "capdroid: using existing WSL2 distro $existing"
        $Distro = $existing
    } else {
        Write-Host "capdroid: installing the $Distro distro (one time, downloads a few hundred MB, no progress bar)..."
        & wsl.exe --install -d $Distro --no-launch
        if ($LASTEXITCODE -ne 0) { throw "wsl --install -d $Distro failed" }
    }
}
& wsl.exe --set-version $Distro 2 2>$null | Out-Null   # make sure it is WSL2, not WSL1

# 2+3. Inside the distro: tools, Android CLI, capdroid checkout -------------
# Everything lives on the Linux filesystem; /mnt (Windows drives) breaks
# Unix sockets and is slow, so nothing capdroid needs is kept there.
$setup = @"
set -e
export DEBIAN_FRONTEND=noninteractive
need=""
command -v python3 >/dev/null || need="`$need python3"
command -v git >/dev/null || need="`$need git"
command -v curl >/dev/null || need="`$need curl ca-certificates"
command -v unzip >/dev/null || need="`$need unzip"
if [ -n "`$need" ]; then
  echo "capdroid: installing inside WSL2:`$need (one time)"
  apt-get update -qq && apt-get install -y -qq `$need
fi
"@
if ((Invoke-Wsl $setup -Root) -ne 0) { throw 'capdroid: WSL2 tool setup failed' }

$setupUser = @"
set -e
trap 'echo "capdroid: setup failed at line `$LINENO: `$BASH_COMMAND"' ERR
echo "capdroid: WSL user=`$(whoami) HOME=`$HOME"
echo "capdroid: step 1/3 Android CLI"
if ! command -v android >/dev/null && [ ! -x "`$HOME/.local/bin/android" ]; then
  echo 'capdroid: installing Google Android CLI inside WSL2 (one time)'
  curl -fsSL https://dl.google.com/android/cli/latest/linux_x86_64/install.sh -o /tmp/android-cli-install.sh
  bash /tmp/android-cli-install.sh || { echo 'capdroid: Android CLI installer failed, retrying verbosely:'; bash -x /tmp/android-cli-install.sh; }
fi
ls -la "`$HOME/.local/bin" 2>/dev/null || echo 'capdroid: no ~/.local/bin after install'
export PATH="`$HOME/.local/bin:`$PATH"
command -v android && android --version || echo 'capdroid: android command still not found'
echo "capdroid: step 2/3 capdroid checkout"
if [ -d "`$HOME/capdroid/.git" ]; then
  git -C "`$HOME/capdroid" fetch -q origin '$Branch' && git -C "`$HOME/capdroid" checkout -q '$Branch' && git -C "`$HOME/capdroid" pull -q --ff-only || true
else
  echo 'capdroid: cloning capdroid inside WSL2 (one time)'
  git clone -b '$Branch' '$Repo' "`$HOME/capdroid"
fi
echo "capdroid: step 3/3 done"
ls "`$HOME/capdroid/capdroid"
"@
if ((Invoke-Wsl $setupUser) -ne 0) { throw 'capdroid: Android CLI / checkout setup failed' }

# 4. Translate Windows paths in arguments, then run --------------------------
$translated = foreach ($a in $CapArgs) {
    if ($a -match '^[A-Za-z]:\\' -and (Test-Path $a)) {
        (& wsl.exe -d $Distro -- wslpath -a ($a -replace '\\', '/')).Trim()
    } else { $a }
}
$quoted = ($translated | ForEach-Object { "'" + ($_ -replace "'", "'\''") + "'" }) -join ' '
exit (Invoke-Wsl "export PATH=`"`$HOME/.local/bin:`$PATH`"; exec python3 -B `"`$HOME/capdroid/capdroid`" $quoted")
