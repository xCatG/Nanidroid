# Built-in shell upgrade verification

JY-PACKAGE-01 replaces the original portrait and adds seven overlays and
surfaces.txt. The paired production and test ZIPs have SHA-256
`f02a6626afa1aaa15e574f13c76b52e39fb0edef444a33cefe1fb172d9b09a73`.

Run `./gradlew.bat --offline testDebugUnitTest ktlintCheck assembleDebug`.
The repository tests cover an old install, a partially copied patch set,
custom dialogue and state, seven shell conflicts, idempotence and 300
animation timings. On the Windows host 597 tests passed and eight symlink
tests skipped. Formatting and assembly succeeded.

For a device replay, use the same isolated debug application ID and debug
signing identity for both builds. Install and launch the baseline at
`bdcc783a`, confirm the old portrait hash, then add a sentinel alongside
the portrait in the test app. Upgrade with `adb install -r`, launch and
wait for startup to finish. Compare the 11 files in
`files/ghost/nanidroid/shell/master` with the ZIP and check the sentinel.
Do not clear storage.

On the API 37 emulator and Pixel 9 Pro (API 37), both isolated
`com.cattailsw.nanidroid.shellcheck` upgrades matched all 11 files and
preserved the sentinel. Emulator frames showed speech, a blink and rest.
A floating overlay obscured part of the Pixel portrait. Visual approval
of the portrait scale and an unobstructed Pixel check remain open.
The release installation was untouched.

## Logical portrait sizing

The shipped square portrait occupies 250 × 250 logical units. A recognized
5:8 replacement fits 250 × 400. Droid remains 235 × 200. Keep the PNG and
animation offsets at native resolution. The stage maps taps back to source
pixels. Imported ghosts and unrecognized replacement portraits retain their
authored sizing.

The API 37 emulator and Pixel 9 Pro showed the resized portrait and companion
in the isolated test app. An emulator tap at (835, 2080) opened Nanidroid help.

## Waist-up delivery

JY-WAIST-02 ships a 1000 × 1600 portrait displayed at 250 × 400 logical
units. The production ZIP and paired fixture have SHA-256
`c9584af8e024022ffd29c71bee2299c8ecc443fa7439eae3c6552d86bf90d39e`.
The square archive is retained only as a JVM fixture. Repeat the device
procedure above with baseline `eee98d6f` for the square-to-waist upgrade.

Both API 37 devices upgraded from the square portrait in the isolated app.
After startup all 11 master files matched the delivery on each device.
The Pixel retained its sentinel. The emulator opened help at (835, 1800)
and captured a blink and return to rest. Both screens showed the hands
and companion. The release app was untouched.

Windows transiently denied fresh-install staging-directory moves in tests.
A separate Java ZIP extraction probe reproduced six denials in 40 worktree
moves, all released after 200 ms. Avoid a worktree-local JUnit temp directory.
The complete unchanged suite with --max-workers=1 --no-watch-fs in the default temp folder passed 602 tests with eight Windows symlink skips. Ktlint and debug assembly succeeded.
