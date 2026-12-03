[CmdletBinding()]
param([string[]]$Serial, [string]$EvidenceDirectory, [switch]$SkipBuild)
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
if (-not $EvidenceDirectory) {
    $EvidenceDirectory = Join-Path $repo ('build/device-qa/' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
}
$null = New-Item -ItemType Directory -Path $EvidenceDirectory -Force
$EvidenceDirectory = (Resolve-Path -LiteralPath $EvidenceDirectory).Path
$adbCommand = Get-Command adb -ErrorAction SilentlyContinue
if ($adbCommand) { $adb = $adbCommand.Source }
else {
    $sdk = $env:ANDROID_HOME
    if (-not $sdk) {
        $sdk = ((Get-Content -LiteralPath (Join-Path $repo 'local.properties') | Where-Object { $_ -match '^sdk\.dir=' }) -replace '^sdk\.dir=', '') -replace '\\:',':' -replace '\\\\','\'
    }
    $adb = Join-Path $sdk 'platform-tools/adb.exe'
}
function Invoke-Adb([string[]]$Arguments) {
    $lines = & $adb @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) { throw ($lines -join [Environment]::NewLine) }
    return ($lines -join [Environment]::NewLine)
}
function Get-Apk([string]$Folder) {
    $directory = Join-Path $repo $Folder
    $meta = Get-Content -Raw -LiteralPath (Join-Path $directory 'output-metadata.json') | ConvertFrom-Json
    if ($meta.elements.Count -ne 1) { throw "Expected a single APK in $directory" }
    return [pscustomobject]@{ Path = (Resolve-Path (Join-Path $directory $meta.elements[0].outputFile)).Path; Id = $meta.applicationId }
}
$targets = @(
    @{ Name='Full'; Main='app/build/outputs/apk/full/debug'; Tests='app/build/outputs/apk/androidTest/full/debug' },
    @{ Name='Play'; Main='app/build/outputs/apk/play/debug'; Tests='app/build/outputs/apk/androidTest/play/debug' },
    @{ Name='Storage'; Tests='core-storage/build/outputs/apk/androidTest/debug' },
    @{ Name='CUA'; Tests='toolpack-cua/build/outputs/apk/androidTest/debug' },
    @{ Name='Linux'; Tests='toolpack-linux/build/outputs/apk/androidTest/debug' },
    @{ Name='Device'; Tests='toolpack-device/build/outputs/apk/androidTest/debug' },
    @{ Name='Office'; Tests='toolpack-office/build/outputs/apk/androidTest/release' }
)
$online = @( (Invoke-Adb @('devices')) -split '\r?\n' | Where-Object { $_ -match '^(\S+)\s+device$' } | ForEach-Object { ($_ -split '\s+')[0] })
if ($Serial) { foreach ($id in $Serial) { if ($id -notin $online) { throw "Device offline: $id" } }; $online = $Serial }
$results = [Collections.Generic.List[object]]::new()
$record = [ordered]@{ status='WaitingForDevice'; devices=@(); suites=$results }
function Save-Record { $record | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $EvidenceDirectory 'device-qa.json') -Encoding UTF8 }
@('format,external_app,source_sha256,reopened_sha256,edit_description,save_as_sha256,evidence_path',
  'DOCX,,,,,,','XLSX,,,,,,','PPTX,,,,,,') | Set-Content -LiteralPath (Join-Path $EvidenceDirectory 'office-roundtrip.csv') -Encoding UTF8
@('case,device_serial,api,page_bytes,result,evidence_path',
  'Room8to9,,,,,','FullAccessibilityProtectedWindow,,,,,','FullGuestWorkspaceRestart,,,,,',
  'FullOfflinePreview,,,,,','PlaySpeechAndFileSharing,,,,,','FontScale200AndTalkBack,,,,,',
  'ARM64PageSize16384,,,,,','EphemeralStorage,,,,,') |
    Set-Content -LiteralPath (Join-Path $EvidenceDirectory 'device-checks.csv') -Encoding UTF8
Save-Record
if (-not $online.Count) {
    foreach ($target in $targets) {
        $results.Add([ordered]@{ suite=$target.Name; status='WaitingForDevice'; count=0 })
    }
    Save-Record
    Write-Output "Waiting for an ADB device. Evidence: $EvidenceDirectory"
    exit 2
}
if (-not $SkipBuild) {
    Push-Location -LiteralPath $repo
    try {
        & .\gradlew.bat :app:assembleFullDebug :app:assemblePlayDebug :app:assembleFullDebugAndroidTest :app:assemblePlayDebugAndroidTest :core-storage:assembleDebugAndroidTest :toolpack-cua:assembleDebugAndroidTest :toolpack-linux:assembleDebugAndroidTest :toolpack-device:assembleDebugAndroidTest :toolpack-office:assembleReleaseAndroidTest '-Pnoema.linux.requireBinaries=true'
        if ($LASTEXITCODE -ne 0) { throw 'Instrumentation APK build failed' }
    } finally { Pop-Location }
}
$record.status = 'Running'
foreach ($id in $online) {
    $prefix = @('-s',$id)
    $pageBytes = & $adb @prefix shell getconf PAGE_SIZE 2>$null
    if ($LASTEXITCODE -ne 0 -or "$pageBytes".Trim() -notmatch '^\d+$') {
        $kernel = & $adb @prefix shell cat /proc/self/smaps 2>$null | Select-String '^KernelPageSize:\s+(\d+) kB' | Select-Object -First 1
        $pageBytes = if ($kernel) { [int]$kernel.Matches[0].Groups[1].Value * 1024 } else { $null }
    }
    $record.devices += [pscustomobject]@{
        serial=$id; api=(Invoke-Adb ($prefix + @('shell','getprop','ro.build.version.sdk'))).Trim()
        model=(Invoke-Adb ($prefix + @('shell','getprop','ro.product.model'))).Trim()
        abi=(Invoke-Adb ($prefix + @('shell','getprop','ro.product.cpu.abi'))).Trim()
        pageBytes=$pageBytes
    }
    foreach ($target in $targets) {
        $row = [ordered]@{ device=$id; suite=$target.Name; status='Failed'; count=0 }
        try {
            $test = Get-Apk $target.Tests
            $apkPaths = if ($target.Main) { @((Get-Apk $target.Main).Path,$test.Path) } else { @($test.Path) }
            foreach ($apkPath in $apkPaths) {
                $receipt = Invoke-Adb ($prefix + @('install','-r','-t',$apkPath))
                if ($receipt -notmatch '(?m)^Success\s*$') { throw "Install failed: $receipt" }
            }
            $output = Invoke-Adb ($prefix + @('shell','am','instrument','-w','-r',($test.Id+'/androidx.test.runner.AndroidJUnitRunner')))
            $log = ($id -replace '[^a-zA-Z0-9_-]','_') + '-' + $target.Name + '.txt'
            $output | Set-Content -LiteralPath (Join-Path $EvidenceDirectory $log) -Encoding UTF8
            if ($output -match 'FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|INSTRUMENTATION_STATUS_CODE: -(1|2|3|4)' -or
                $output -notmatch '(?m)^OK \((\d+) tests?\)\s*$') { throw "No complete passing runner receipt. See $log" }
            $row.count = [int]$Matches[1]
            if ($row.count -lt 1) { throw 'Runner executed zero tests' }
            $row.status='Passed'
        } catch { $row.error = $_.Exception.Message }
        $results.Add($row)
        Save-Record
    }
}
$record.status = if (@($results | Where-Object { $_.status -ne 'Passed' }).Count) { 'Failed' } else { 'Passed' }
Save-Record
Write-Output ("{0}. Evidence: {1}" -f $record.status,$EvidenceDirectory)
if ($record.status -ne 'Passed') { exit 1 }
