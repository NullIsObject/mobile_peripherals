param(
    [string]$DeviceSerial = '',
    [int]$MinimumDelta = 20
)

$ErrorActionPreference = 'Stop'

$adb = Get-Command adb -ErrorAction Stop
if ([string]::IsNullOrWhiteSpace($DeviceSerial)) {
    $DeviceSerial =
        (& $adb.Source devices) |
            Select-String -Pattern '^(\S+)\s+device$' |
            Where-Object { $_.Matches[0].Groups[1].Value -notmatch '^emulator-' } |
            Select-Object -First 1 |
            ForEach-Object { $_.Matches[0].Groups[1].Value }
}
if ([string]::IsNullOrWhiteSpace($DeviceSerial)) {
    throw 'No physical ADB device is connected.'
}
$env:ANDROID_SERIAL = $DeviceSerial

$devices = & $adb.Source devices
if (($devices | Select-String -Pattern '\sdevice$').Count -eq 0) {
    throw 'No ADB device is connected.'
}

function Wait-ForAppForeground {
    param([int]$TimeoutSeconds = 15)

    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    do {
        $activity =
            & $adb.Source shell dumpsys activity activities |
                Select-String -Pattern 'topResumedActivity|mResumedActivity'
        if ($activity -match 'com\.example\.mobile_peripherals') {
            return
        }
        Start-Sleep -Milliseconds 500
    } while ((Get-Date) -lt $deadline)

    throw 'The touchpad app did not reach the foreground.'
}

& $adb.Source shell am start `
    -n com.example.mobile_peripherals/.MainActivity | Out-Null
Wait-ForAppForeground
Start-Sleep -Seconds 3

$log = (& $adb.Source logcat -d -v brief) -join "`n"
if ($log -notmatch 'HID app registered; kind=COMPACT; bytes=330; contacts=3') {
    throw 'The current three-contact PTP descriptor is not registered.'
}

$touchpad =
    Get-PnpDevice -PresentOnly -Class HIDClass |
        Where-Object {
            $_.FriendlyName -eq 'HID-compliant touch pad' -and
            $_.InstanceId -match '0001038F'
        } |
        Select-Object -First 1
$configuration =
    Get-PnpDevice -PresentOnly -Class HIDClass |
        Where-Object {
            $_.FriendlyName -eq 'Microsoft Input Configuration Device' -and
            $_.InstanceId -match '0001038F'
        } |
        Select-Object -First 1
if ($null -eq $touchpad -or $null -eq $configuration) {
    throw 'Windows did not create both PTP HID child devices.'
}
if ($touchpad.Status -ne 'OK' -or $configuration.Status -ne 'OK') {
    throw 'Windows reported a problem with a PTP HID child device.'
}

$instrumentation =
    (& $adb.Source shell am instrument -w -r `
        -e class com.example.mobile_peripherals.ThreeFingerGestureTest `
        com.example.mobile_peripherals.test/androidx.test.runner.AndroidJUnitRunner) -join "`n"
if ($instrumentation -notmatch 'OK \(1 test\)') {
    throw "Three-finger instrumentation test failed:`n$instrumentation"
}

Start-Sleep -Seconds 1
$logAfterGesture = (& $adb.Source logcat -d -v brief) -join "`n"
if ($logAfterGesture -notmatch 'Injected three-finger up swipe') {
    throw 'The three-finger gesture was not injected.'
}
if ($logAfterGesture -notmatch 'TOUCH_FRAME contacts=3') {
    throw 'The app did not emit a three-contact PTP report.'
}
if ($logAfterGesture -notmatch 'TOUCH_FRAME_RESULT sent=true contacts=3') {
    throw 'Windows did not accept a three-contact PTP report.'
}

& $adb.Source shell am force-stop com.example.mobile_peripherals
& $adb.Source shell am start -n com.example.mobile_peripherals/.MainActivity | Out-Null
Wait-ForAppForeground
Start-Sleep -Seconds 10

Add-Type -AssemblyName System.Windows.Forms
$screen = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
$center = New-Object System.Drawing.Point(
    [int]($screen.Width / 2),
    [int]($screen.Height / 2)
)

function Measure-CursorSwipe {
    param(
        [int]$X1,
        [int]$Y1,
        [int]$X2,
        [int]$Y2
    )

    for ($attempt = 0; $attempt -lt 4; $attempt++) {
        [System.Windows.Forms.Cursor]::Position = $center
        Start-Sleep -Milliseconds 200
        $before = [System.Windows.Forms.Cursor]::Position
        & $adb.Source shell input swipe $X1 $Y1 $X2 $Y2 900
        Start-Sleep -Seconds 1
        $after = [System.Windows.Forms.Cursor]::Position
        $result =
            [pscustomobject]@{
                Dx = $after.X - $before.X
                Dy = $after.Y - $before.Y
            }
        if ([Math]::Abs($result.Dx) -ge $MinimumDelta -or
            [Math]::Abs($result.Dy) -ge $MinimumDelta
        ) {
            return $result
        }
        Start-Sleep -Seconds 2
    }

    return $result
}

$vertical = Measure-CursorSwipe -X1 600 -Y1 900 -X2 600 -Y2 1500
if ([Math]::Abs($vertical.Dx) -gt 2 -or
    $vertical.Dy -lt $MinimumDelta
) {
    throw "Vertical swipe was not mapped to vertical cursor motion: dx=$($vertical.Dx) dy=$($vertical.Dy)."
}

$horizontal = Measure-CursorSwipe -X1 300 -Y1 1300 -X2 900 -Y2 1300
if ([Math]::Abs($horizontal.Dy) -gt 2 -or
    $horizontal.Dx -lt $MinimumDelta
) {
    throw "Horizontal swipe was not mapped to horizontal cursor motion: dx=$($horizontal.Dx) dy=$($horizontal.Dy)."
}

Write-Host (
    "PASS: three-contact PTP reports were accepted by Windows; " +
        "cursor axes verified " +
        "(vertical dy=$($vertical.Dy), horizontal dx=$($horizontal.Dx))."
)
