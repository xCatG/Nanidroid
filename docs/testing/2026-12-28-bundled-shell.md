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
