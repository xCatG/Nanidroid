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
