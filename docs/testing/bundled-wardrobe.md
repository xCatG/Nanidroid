# Bundled wardrobe and sketch checks

The app asset and test resource are identical copies of `nanidroid.zip`.
Use `BundledGhostRepository.BUNDLED_SHA256` to verify the asset. The archive
uses JY-MOODS-03 with the HD companion. Each of the three large portraits
and three entry images has a 64-color palette. Shared animation layers
retain their original colors.

Run `./gradlew testDebugUnitTest --tests '*BundledManzaiTest' --tests '*BundledGhostRepositoryTest'`.
The playback test walks the six index pages and checks both speakers across
three languages and three outfits. The repository tests cover the original
and waist-up releases, interrupted upgrades and edited files. Run the
symlink tests on a host with permission to create links.

On a disposable install, tap Jiayu and scroll the balloon up to earlier
choices. Choose Outfits, then Blazer, then Scarf and gloves. Restart the
process and check the scarf persists. Choose Comedy sketches and New Look.
Check the talking and resting faces, scarf and unchanged companion during
both turns. Use Expressions to cycle through the faces.

The API 31 emulator covered both outfits, a cold restart and New Look.
Physical-device checks and automatic weather selection are outside this run.

## Idle conversation

Each localized `manzai.txt` opts into the built-in SHIORI's timer with
`OnSecondChange@idle,60,120,OnNanidroidManzai,\_w[3000]\0\c\s0\1\c\e`.
The fields give the minimum and maximum idle seconds, numbered event
prefix and automatic ending. The ending replaces the first choice and
everything after it. At least two matching events are required to avoid
immediate repeats. A regular `OnSecondChange` handler takes precedence.
This directive belongs to Nanidroid's dictionary format.

Dismiss onboarding, leave the stage visible and wait up to two minutes.
Check that the sketch ends without choices and the selected uniform stays
on. Leave a menu open for another two minutes to verify it remains available.
The virtual-clock test is `HostUiRequestTest.bundledIdleTalkWaitsForDismissalAndResumedTimeAndDoesNotQueueBehindMenus`.
