# Built-in HD shell upgrade verification

The production and test archives pair JY-WAIST-02 with JY-DROID-HD-01.
Both have SHA-256
`5e86232192ab7f1bc2d349ce38dec215a57815d5768666bf1ea10833fe6ebe97`.
The 254,583-byte archive uses a 64-color indexed PNG for surface0000.png.
The companion and seven animation patches retain their original HD bytes.
Both canvases are four times the published dimensions. The stage scale applies
to 1000 × 1600 and 940 × 800 together. Taps map to each native canvas.

## Local checks

Run `./gradlew.bat --offline testDebugUnitTest ktlintCheck assembleDebug --max-workers=1 --no-watch-fs`.
The original PNG fixtures come from the published archive at `bdcc783a`.
The migration writes missing animation files first, then replaces the
original companion, then the portrait. Each replacement is atomic. The
original portrait hash makes a partial update retryable, including a stop
between the companion and portrait replacements. Unknown companion bytes
or a missing companion stop the update before any shell files are written.

Tests cover the original pair, interrupted upgrades, seven customization
conflicts, a missing companion, idempotence, saved state, tap coordinates
and 300 animation timings. Windows ran 599 tests successfully and skipped
eight symlink tests. Formatting and debug assembly succeeded.

## Device replay

Build `bdcc783a` and the PR with the same isolated debug application ID
and signing identity. Launch the baseline, verify all three original files
in `files/ghost/nanidroid/shell/master` and add a sentinel in that directory.
Use `adb install -r` to install the PR over the baseline without clearing
data. Launch it and compare all 11 shell files with the new ZIP by SHA-256.
Confirm the sentinel remains. Tap Droid-kun for App tools and the portrait
for the introduction menu.

The final indexed PNG was checked in a fresh isolated app on the Pixel 9 Pro.
The installed portrait matched the ZIP and the production debug APK. The
wallpaper showed through the transparent background. Speech, a full blink
and return to rest, and the portrait tap menu were visible. On API 31,
the companion tap, menu and release-policy bounds tests passed.

The following API 37 upgrade observations used the full-color portrait before
palette reduction. On the emulator all three original and 11 upgraded hashes matched.
The sentinel survived. A System UI timeout during the package update
cleared after selecting Wait. A second launch retained the upgraded files.
Both characters and their menus were visible and responded to taps.

On the Pixel 9 Pro (API 37), all three baseline hashes and all 11 upgraded
file hashes matched. The sentinel survived the upgrade in the isolated app.
The unlocked Pixel showed both characters on a common baseline. Tapping
Droid-kun opened App tools and tapping the portrait opened the introduction
menu. The center of the HD companion maps to native coordinates (470, 400).
