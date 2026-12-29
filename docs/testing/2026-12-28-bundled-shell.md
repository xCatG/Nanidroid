# Built-in shell upgrade verification

JY-WAIST-02 replaces the original portrait and adds three blink overlays,
four speech overlays and surfaces.txt. The paired production and test ZIPs
have SHA-256
`c9584af8e024022ffd29c71bee2299c8ecc443fa7439eae3c6552d86bf90d39e`.

The 1000 × 1600 portrait occupies 250 × 400 logical units alongside the
235 × 200 companion. Animation offsets and taps use native pixels.
Imported ghosts and unrecognized portraits retain their authored sizing.

## Local checks

Run `./gradlew.bat --offline testDebugUnitTest ktlintCheck assembleDebug --max-workers=1 --no-watch-fs`.
The repository tests reconstruct the original installation using
`previous-bundled-surface0000.png`. They exercise upgrades, partial copies,
custom dialogue and state, seven shell conflicts, idempotence and 300
animation timings. The geometry tests check the waist-up portrait's scale
and tap coordinates.

Windows has intermittently denied fresh-install staging directory moves.
A separate Java ZIP extraction probe reproduced six denials in 40 worktree
moves, all released after 200 ms. Use the default JUnit temporary directory.

## Device replay

Use the same isolated debug application ID and debug signing identity for
both builds. Install and launch the baseline at `bdcc783a`, confirm the old
portrait hash, then add a sentinel alongside the portrait in the test app.
Upgrade with `adb install -r`, launch and wait for startup to finish.
Compare the 11 files in `files/ghost/nanidroid/shell/master` with the ZIP
and check the sentinel. Do not clear storage.

Earlier API 37 emulator and Pixel 9 Pro checks of the waist-up artwork
showed the hands and companion. The emulator opened help at (835, 1800)
and captured a blink and return to rest. These checks covered rendering.
The direct upgrade from the original portrait is covered by JVM tests.
