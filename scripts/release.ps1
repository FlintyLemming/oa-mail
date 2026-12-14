<#
.SYNOPSIS
    Prepares and tags a formal OA Mail release on Windows (PowerShell 5.1 compatible).

.DESCRIPTION
    Validates repository state, updates version.properties when bumping the version,
    runs unit tests (unless -SkipTests is specified), creates a release commit when
    version.properties changed, and creates an annotated Git tag v<Version>.
    Never pushes to origin unless -Push is explicitly provided.

.PARAMETER Version
    Target SemVer version without a leading "v" (for example: 0.1.0, 0.2.0, 0.2.0-rc.1).

.PARAMETER VersionCode
    Optional positive integer Android versionCode. When omitted, auto-increments
    current VERSION_CODE + 1 if -Version differs from current VERSION_NAME, or keeps
    current VERSION_CODE when tagging the current version.

.PARAMETER DryRun
    Runs all preflight checks and prints the release plan without modifying files,
    running Gradle, committing, tagging, or pushing.

.PARAMETER SkipTests
    Skips running .\gradlew.bat testDebugUnitTest before committing and tagging.

.PARAMETER Push
    Explicitly pushes the current branch and new tag to origin after creating the tag.
    Defaults to $false.

.EXAMPLE
    .\scripts\release.ps1 -Version 0.1.0 -DryRun

.EXAMPLE
    .\scripts\release.ps1 -Version 0.2.0

.EXAMPLE
    .\scripts\release.ps1 -Version 0.2.0 -Push
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$Version,

    [Parameter(Mandatory = $false)]
    [Nullable[int]]$VersionCode = $null,

    [switch]$DryRun,

    [switch]$SkipTests,

    [switch]$Push
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Invoke-NativeCapture {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [Parameter(Mandatory = $false)][string[]]$Arguments = @()
    )

    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $rawOutput = @(& $FilePath @Arguments 2>&1)
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousPreference
    }

    $lines = @()
    foreach ($item in $rawOutput) {
        if ($null -ne $item) {
            $lines += $item.ToString()
        }
    }

    return [PSCustomObject]@{
        ExitCode = $exitCode
        Lines    = $lines
        Output   = ($lines -join [Environment]::NewLine).Trim()
    }
}

function Invoke-CheckedCommand {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [Parameter(Mandatory = $false)][string[]]$Arguments = @()
    )

    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $FilePath @Arguments
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousPreference
    }

    if ($exitCode -ne 0) {
        $argText = $Arguments -join ' '
        throw "Command failed with exit code ${exitCode}: $FilePath $argText"
    }
}

function Resolve-JavaHomeForGradle {
    if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
        $javaExe = Join-Path $env:JAVA_HOME 'bin\java.exe'
        if (Test-Path -LiteralPath $javaExe) {
            return
        }
    }

    if (Get-Command -Name 'java' -ErrorAction SilentlyContinue) {
        return
    }

    $candidates = @()
    if (-not [string]::IsNullOrWhiteSpace($env:ProgramFiles)) {
        $candidates += (Join-Path $env:ProgramFiles 'Android\Android Studio\jbr')
    }
    if (-not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
        $candidates += (Join-Path $env:LOCALAPPDATA 'Programs\Android Studio\jbr')
    }

    foreach ($candidate in $candidates) {
        $javaExe = Join-Path $candidate 'bin\java.exe'
        if (Test-Path -LiteralPath $javaExe) {
            $env:JAVA_HOME = $candidate
            Write-Host "Using detected Android Studio JBR at JAVA_HOME=$candidate" -ForegroundColor DarkGray
            return
        }
    }

    throw "JAVA_HOME is not set and 'java' was not found on PATH. Set JAVA_HOME to JDK 17+ (or pass -SkipTests)."
}

try {
    # Validate SemVer format (without leading 'v')
    if ($Version.StartsWith('v') -or $Version.StartsWith('V')) {
        throw "Pass -Version without a leading 'v' (for example: -Version $($Version.Substring(1)))."
    }

    $semverPattern = '^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$'
    if ($Version -cnotmatch $semverPattern) {
        throw "Invalid -Version '$Version'. Expected strict SemVer matching $semverPattern (for example: 0.2.0 or 0.2.0-rc.1)."
    }

    $tag = "v$Version"
    $repoRoot = Split-Path -Parent $PSScriptRoot
    $versionFilePath = Join-Path $repoRoot 'version.properties'

    if (-not (Test-Path -LiteralPath (Join-Path $repoRoot '.git'))) {
        throw "Repository root '$repoRoot' does not contain a .git directory."
    }

    if (-not (Test-Path -LiteralPath $versionFilePath)) {
        throw "Missing repository-root version.properties at '$versionFilePath'."
    }

    if (-not (Get-Command -Name 'git' -ErrorAction SilentlyContinue)) {
        throw "git was not found on PATH."
    }

    Push-Location -LiteralPath $repoRoot
    try {
        # Ensure we are on a named branch (not detached HEAD)
        $branchResult = Invoke-NativeCapture -FilePath 'git' -Arguments @('rev-parse', '--abbrev-ref', 'HEAD')
        if ($branchResult.ExitCode -ne 0) {
            throw "Unable to determine current Git branch: $($branchResult.Output)"
        }
        $currentBranch = $branchResult.Output
        if ([string]::IsNullOrWhiteSpace($currentBranch) -or $currentBranch -eq 'HEAD') {
            throw "Cannot prepare a formal release from a detached HEAD. Checkout a branch (for example: main) first."
        }

        # Ensure working tree is clean
        $statusResult = Invoke-NativeCapture -FilePath 'git' -Arguments @('status', '--porcelain')
        if ($statusResult.ExitCode -ne 0) {
            throw "Unable to inspect Git working tree status: $($statusResult.Output)"
        }
        if ($statusResult.Lines.Count -gt 0) {
            Write-Host "Working tree has uncommitted changes:" -ForegroundColor Red
            foreach ($line in $statusResult.Lines) {
                Write-Host "  $line" -ForegroundColor Red
            }
            throw "Working tree must be clean before creating a release."
        }

        # Parse version.properties
        $originalRawContent = [System.IO.File]::ReadAllText($versionFilePath, [System.Text.Encoding]::UTF8)
        $lines = $originalRawContent -split "`r?`n"

        $currentVersionName = $null
        $currentVersionCodeRaw = $null

        foreach ($rawLine in $lines) {
            $trimmed = $rawLine.Trim()
            if ([string]::IsNullOrEmpty($trimmed) -or $trimmed.StartsWith('#') -or $trimmed.StartsWith('!')) {
                continue
            }
            $eqIndex = $trimmed.IndexOf('=')
            if ($eqIndex -lt 1) {
                continue
            }
            $key = $trimmed.Substring(0, $eqIndex).Trim()
            $val = $trimmed.Substring($eqIndex + 1).Trim()
            if ($key -eq 'VERSION_NAME') {
                $currentVersionName = $val
            } elseif ($key -eq 'VERSION_CODE') {
                $currentVersionCodeRaw = $val
            }
        }

        if ([string]::IsNullOrWhiteSpace($currentVersionName) -or [string]::IsNullOrWhiteSpace($currentVersionCodeRaw)) {
            throw "version.properties must contain non-empty VERSION_NAME and VERSION_CODE entries."
        }

        if ($currentVersionCodeRaw -notmatch '^[1-9][0-9]*$') {
            throw "version.properties has invalid VERSION_CODE '$currentVersionCodeRaw'. Expected a positive integer."
        }
        $currentVersionCode = [int]$currentVersionCodeRaw

        # Determine and validate target VERSION_CODE
        $isVersionBump = ($Version -cne $currentVersionName)
        if ($null -eq $VersionCode) {
            if ($isVersionBump) {
                if ($currentVersionCode -ge [int]::MaxValue) {
                    throw "Current VERSION_CODE ($currentVersionCode) cannot be auto-incremented."
                }
                $targetVersionCode = $currentVersionCode + 1
            } else {
                $targetVersionCode = $currentVersionCode
            }
        } else {
            $targetVersionCode = [int]$VersionCode
            if ($targetVersionCode -lt 1) {
                throw "Invalid -VersionCode $targetVersionCode. Expected a positive integer >= 1."
            }
            if ($isVersionBump -and ($targetVersionCode -le $currentVersionCode)) {
                throw "Bumping VERSION_NAME from '$currentVersionName' to '$Version' requires VERSION_CODE to increase (current: $currentVersionCode, requested: $targetVersionCode)."
            }
            if ((-not $isVersionBump) -and ($targetVersionCode -lt $currentVersionCode)) {
                throw "VERSION_CODE cannot decrease (current: $currentVersionCode, requested: $targetVersionCode)."
            }
        }

        # Verify tag does not already exist locally
        $localTagResult = Invoke-NativeCapture -FilePath 'git' -Arguments @('rev-parse', '-q', '--verify', "refs/tags/$tag")
        if ($localTagResult.ExitCode -eq 0) {
            throw "Local Git tag '$tag' already exists."
        }

        # Verify tag does not already exist on origin (if origin remote is configured)
        $hasOrigin = $false
        $originResult = Invoke-NativeCapture -FilePath 'git' -Arguments @('remote', 'get-url', 'origin')
        if ($originResult.ExitCode -eq 0) {
            $hasOrigin = $true
            $remoteTagResult = Invoke-NativeCapture -FilePath 'git' -Arguments @('ls-remote', '--exit-code', '--tags', 'origin', "refs/tags/$tag")
            if ($remoteTagResult.ExitCode -eq 0) {
                throw "Remote Git tag '$tag' already exists on 'origin'."
            } elseif ($remoteTagResult.ExitCode -ne 2) {
                throw "Failed to check remote tags on 'origin' (exit code $($remoteTagResult.ExitCode)): $($remoteTagResult.Output)"
            }
        } elseif ($Push) {
            throw "Cannot use -Push because Git remote 'origin' is not configured."
        }

        $versionFileChanged = ($Version -cne $currentVersionName) -or ($targetVersionCode -ne $currentVersionCode)

        # Build updated version.properties content (UTF-8 without BOM, LF endings)
        $updatedLines = New-Object System.Collections.Generic.List[string]
        $replacedName = $false
        $replacedCode = $false

        foreach ($rawLine in $lines) {
            $trimmed = $rawLine.Trim()
            if ($trimmed -match '^VERSION_NAME\s*=') {
                $updatedLines.Add("VERSION_NAME=$Version")
                $replacedName = $true
            } elseif ($trimmed -match '^VERSION_CODE\s*=') {
                $updatedLines.Add("VERSION_CODE=$targetVersionCode")
                $replacedCode = $true
            } else {
                $updatedLines.Add($rawLine)
            }
        }
        if (-not $replacedName) {
            $updatedLines.Add("VERSION_NAME=$Version")
        }
        if (-not $replacedCode) {
            $updatedLines.Add("VERSION_CODE=$targetVersionCode")
        }
        while (($updatedLines.Count -gt 0) -and [string]::IsNullOrEmpty($updatedLines[$updatedLines.Count - 1])) {
            $updatedLines.RemoveAt($updatedLines.Count - 1)
        }
        $newVersionFileContent = ($updatedLines -join "`n") + "`n"

        # Print release summary
        Write-Host ""
        Write-Host "OA Mail Release Plan" -ForegroundColor Cyan
        Write-Host "  Branch       : $currentBranch"
        Write-Host "  VERSION_NAME : $currentVersionName -> $Version"
        Write-Host "  VERSION_CODE : $currentVersionCode -> $targetVersionCode"
        Write-Host "  Git Tag      : $tag"
        Write-Host "  Commit       : $(if ($versionFileChanged) { "chore(release): $tag" } else { '(none - version.properties unchanged)' })"
        Write-Host "  Unit Tests   : $(if ($SkipTests) { 'SKIPPED (-SkipTests)' } else { '.\gradlew.bat testDebugUnitTest' })"
        Write-Host "  Push Remote  : $(if ($Push) { "YES (git push --atomic origin $currentBranch $tag)" } else { 'NO (local only)' })"
        Write-Host ""

        if ($DryRun) {
            Write-Host "[DryRun] All preflight checks passed. No files, commits, tags, or remote refs were modified." -ForegroundColor Yellow
            Write-Host ""
            Write-Host "Actions that would run:" -ForegroundColor Cyan
            $step = 1
            if ($versionFileChanged) {
                Write-Host "  $step. Update version.properties -> VERSION_NAME=$Version, VERSION_CODE=$targetVersionCode"
                $step++
            }
            if (-not $SkipTests) {
                Write-Host "  $step. .\gradlew.bat testDebugUnitTest"
                $step++
            }
            if ($versionFileChanged) {
                Write-Host "  $step. git add -- version.properties"
                Write-Host "     git commit -m `"chore(release): $tag`""
                $step++
            }
            Write-Host "  $step. git tag -a `"$tag`" -m `"Release $tag`""
            $step++
            if ($Push) {
                Write-Host "  $step. git push --atomic origin $currentBranch $tag"
            } else {
                Write-Host ""
                Write-Host "Next step after running without -DryRun:" -ForegroundColor Cyan
                Write-Host "  git push origin $currentBranch $tag"
            }
            exit 0
        }

        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        $wroteVersionFile = $false

        try {
            if ($versionFileChanged) {
                [System.IO.File]::WriteAllText($versionFilePath, $newVersionFileContent, $utf8NoBom)
                $wroteVersionFile = $true
                Write-Host "Updated version.properties (VERSION_NAME=$Version, VERSION_CODE=$targetVersionCode)." -ForegroundColor Green
            }

            if (-not $SkipTests) {
                Resolve-JavaHomeForGradle
                Write-Host "Running unit tests (.\gradlew.bat testDebugUnitTest)..." -ForegroundColor Cyan
                Invoke-CheckedCommand -FilePath '.\gradlew.bat' -Arguments @('testDebugUnitTest')
            }
        } catch {
            if ($wroteVersionFile) {
                [System.IO.File]::WriteAllText($versionFilePath, $originalRawContent, $utf8NoBom)
                Write-Warning "Restored version.properties to its previous contents after failure."
            }
            throw
        }

        if ($versionFileChanged) {
            Invoke-CheckedCommand -FilePath 'git' -Arguments @('add', '--', 'version.properties')
            Invoke-CheckedCommand -FilePath 'git' -Arguments @('commit', '-m', "chore(release): $tag")
        }

        Invoke-CheckedCommand -FilePath 'git' -Arguments @('tag', '-a', $tag, '-m', "Release $tag")
        Write-Host "Created annotated Git tag '$tag'." -ForegroundColor Green

        if ($Push) {
            Write-Host "Pushing '$currentBranch' and '$tag' to origin..." -ForegroundColor Cyan
            Invoke-CheckedCommand -FilePath 'git' -Arguments @('push', '--atomic', 'origin', $currentBranch, $tag)
            Write-Host "Pushed '$currentBranch' and '$tag' to origin. GitHub Actions will build and publish the release." -ForegroundColor Green
        } else {
            Write-Host ""
            Write-Host "Release prepared locally (not pushed)." -ForegroundColor Green
            Write-Host "Run the following command when ready to publish via GitHub Actions:" -ForegroundColor Cyan
            Write-Host "  git push origin $currentBranch $tag"
            if (-not $hasOrigin) {
                Write-Warning "Git remote 'origin' is not currently configured."
            }
        }
    } finally {
        Pop-Location
    }
} catch {
    [Console]::Error.WriteLine("ERROR: $($_.Exception.Message)")
    exit 1
}
