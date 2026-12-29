# Expression memory on Android

The three-outfit JY-MOODS-03 archive has 78 expression entries that each
place one face inside a 250 × 400 body. Sharing the decoded body and patch
avoids 78 × 250 × 400 × 4 bytes (29.75 MiB) of flattened ARGB bitmaps.
The stage also skips the offscreen layer unless interpolation needs it.
The savings depend on the shell. The three-outfit archive was used only
in the isolated benchmark builds. The shipped 64-color guide lacks those
78 entries, so the measurements below do not predict its memory savings.

## Speech comparison

Use the same isolated shellcheck package and asset ZIP in both builds
(SHA-256 `de1d40e59122662c8f069b0b7bc69f2e355cb79caf6e4aefc10478495aadaf6b`).
Run the old renderer, new renderer twice, then old renderer again.
Start a fresh process each time, wait two seconds after the first HD frame,
then trigger the same speech sequence on 208, 302 and 427. Start sampling
`adb shell dumpsys meminfo <pid>` after 1.15 seconds, taking six samples
with 750 ms between calls. Check the draw log for all three IDs.

API 31 small phone emulator, MiB, maximum sampled values per run

| Renderer | Total PSS | Native heap allocated |
| --- | ---: | ---: |
| Old 1 | 132.1 | 79.2 |
| New 1 | 97.4 | 49.4 |
| New 2 | 107.0 | 49.3 |
| Old 2 | 152.5 | 79.2 |

All four logs include all three IDs. Sampling was asynchronous and did
not consistently catch mouth movement on 208. The emulator reported zero
graphics PSS.

Pixel 9 Pro, MiB, same sequence and sampling, excluding the idle sample

| Renderer | Median PSS | Peak PSS | Peak native heap allocated | Peak graphics PSS |
| --- | ---: | ---: | ---: | ---: |
| Old 1 | 264.0 | 271.5 | 77.1 | 123.4 |
| New 1 | 227.7 | 235.3 | 47.2 | 117.2 |
| New 2 | 228.1 | 236.1 | 47.2 | 117.2 |
| Old 2 | 264.3 | 271.8 | 77.1 | 123.4 |

Each Pixel log recorded the trigger and both two and three layers for
every speech ID. The mean of the two sampled peaks fell by 36.0 MiB
(13.3%). The earlier 303 MiB observation did not recur in this workload.
The local probe APKs and launch scripts are build artifacts. For regression
coverage without the probe, run StageGeometryTest on the JVM and
SharedOverlayTest, AnimatedSurfaceTest and SurfaceComposerTest on Android.
