# SPDX-License-Identifier: GPL-3.0-or-later
# Builds the Windows app, the Android app and the sync server into the folder "dist".
# Everything that is needed for that is in the folder "tools", nothing has to be installed.
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$dist = Join-Path $root 'dist'

$env:JAVA_HOME = (Get-ChildItem "$root\tools\jdk" -Directory | Select-Object -First 1).FullName
$env:GRADLE_USER_HOME = "$root\tools\gradle-home"
$env:ANDROID_HOME = "$root\tools\android-sdk"
$env:ANDROID_USER_HOME = "$root\tools\android-user" # Contains the key that signs the Android app
$gradle = (Get-ChildItem "$root\tools\gradle" -Directory | Select-Object -First 1).FullName

# Android and the update function need a higher number for every version, see AppUpdates.kt
$version = git -C $root rev-list --count HEAD
if ($LASTEXITCODE -ne 0) { throw 'The version number could not be determined' }

& "$gradle\bin\gradle.bat" -p $root --console=plain "-DversionCodeOverride=$version" `
    "-DversionNameSuffix=-sync.$version" :syncCore:test :desktopApp:test :extractorPatch:test `
    :desktopApp:createDistributable :app:assembleSync
if ($LASTEXITCODE -ne 0) { throw 'The build has failed, see above' }

# The sync server is Node.js, it is copied as it is
Push-Location "$root\syncServer"
node --test "test/*.test.mjs"
$serverTests = $LASTEXITCODE
Pop-Location
if ($serverTests -ne 0) { throw 'The sync server tests have failed, see above' }

function Copy-Folder($from, $to) {
    robocopy $from $to /MIR /NJH /NJS /NDL /NFL /NP /R:2 /W:1 | Out-Null
    if ($LASTEXITCODE -ge 8) { throw "Cannot write to $to. Is NewPipe still running?" }
}

Copy-Folder "$root\desktopApp\build\compose\binaries\main\app\NewPipe" "$dist\NewPipe"
Copy-Folder "$root\syncServer\src" "$dist\sync-server\src"
Copy-Folder "$root\syncServer\docker" "$dist\sync-server\docker"
Copy-Item "$root\syncServer\package.json" "$dist\sync-server"
Copy-Item "$root\app\build\outputs\apk\sync\app-sync.apk" "$dist\NewPipe-Sync.apk"

& "$gradle\bin\gradle.bat" --stop | Out-Null
Write-Host "Done: $dist"
exit 0
