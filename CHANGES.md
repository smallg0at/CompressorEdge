# In-place rewrite fork — changes vs upstream

This fork keeps Compressor Edge's UI, queue, presets and background service and
replaces two things: **where the result goes** (over the original file, atomically)
and **how the bitrate is chosen** (cap / ratio / quality, with an honest HDR guard).

Upstream MIT license is unchanged (see `LICENSE`). Upstream commit at fork time:
see git tag `baseline`.

## Release build

`app/build.gradle.kts` reads `keystore.properties` (git-ignored):
`storeFile`, `storePassword`, `keyAlias`, `keyPassword`. Without it,
`assembleRelease` produces an unsigned APK. The key generated for this fork is
`keystore/compressedge-release.jks`; **back it up** — losing it means a new
signature and an uninstall/reinstall for every user. See
`keystore.properties.example`.

## What is new

### 1. In-place replacement (`pipeline/`)

Instead of writing `cacheDir/compressed_videos/<name>_Compressed.mp4` and asking
the user to save a copy, the encoder writes a hidden sibling

```
<dir>/.<name>.compressedge.tmp
```

then the file is finalised and swapped in:

1. `Mp4TimePatcher` rewrites the MP4 in place (under 4 GiB, moov already at the
   tail from `Transformer`): patches `mvhd`/`tkhd` creation+modification times to
   the original, copies the source `udta` block as a whole (all child boxes such
   as `©xyz`/`©day`, including a top-level `udta`; the muxer's target-only boxes
   are kept), and restores the `colr` box when tone-mapping or a container
   rewrite dropped it. The original `colr` payload is preferred; otherwise the
   parsed HDR metadata is rebuilt as `nclx`. SDR output gets an explicit
   `ColorInfo` (BT.709 / BT.601 / BT.2020 primaries, source range, SDR transfer)
   so the encoder receives `KEY_COLOR_*` instead of vendor defaults; forced SDR
   tone-mapping uses BT.709 limited.
2. `VideoVerifier` decodes first/middle/last frames and rejects the output if any
   frame fails, if the file size is not smaller than the original, if the video
   stream disappeared, or if a 10-bit source came back 8-bit.
3. `SafeReplacer` copies the source timestamps **with nanoseconds** onto the temp
   file (`touch -r`, see note below), moves the original to `.<name>.compressedge.bak`,
   renames the temp over the source, restores timestamps on the final path, then
   deletes the backup.
4. `MediaStoreSupport` rescans only the parent directory and verifies that the
   row kept `datetaken` and the second-resolution `date_modified`. The row `_id`
   may change; no `ContentResolver.update` is used.
5. Any failure rolls the backup back and leaves the original untouched.

Crash recovery (`CrashRecovery`) restores or cleans abandoned temp files at app
start; `TrashJanitor` removes leftover `.compressedge.tmp/.bak` files.

Requirements:

- `MANAGE_EXTERNAL_STORAGE` (All files access). Without it, in-place mode is
  disabled and the app falls back to the original copy-out behaviour.
- The source must resolve to a real file path. `utils/PathResolver` tries, in
  order: MediaStore `relative_path` + `display_name`, the deprecated `DATA`
  column, `/proc/self/fd/<n>` readlink, and a unique library-wide filename match.
  If none works, in-place mode is skipped with a visible reason.

Nanosecond note: on the Xiaomi FUSE mount used for testing,
`Files.setAttribute("unix:lastModifiedTime")` silently truncates to whole
seconds. `SafeReplacer` therefore copies timestamps with toybox `touch -r`,
which preserves nanoseconds, and still verifies the result before swapping.

### 2. Bitrate policy (`policy/BitratePolicy.kt`)

Four modes, all producing a concrete `Verdict`:

| Mode | Target |
| --- | --- |
| `CAP` | resolution cap: 1080p 8 Mbps, 1440p 12, 4K 18, 8K 40 |
| `RATIO` | source bitrate × percentage (default 70%) |
| `QUALITY` | bpp × display width × height × min(fps, 60) |
| `TARGET_SIZE` | legacy absolute size in MB |

- HDR ×1.2 on CAP/QUALITY.
- Quality tiers (bpp): HEVC 0.05 / 0.08 / 0.12, H.264 0.08 / 0.12 / 0.18.
- `TARGET_SIZE` is capped at 95% of the source bitrate, so a target equal to or
  larger than the source turns into `SKIP`.
- Every mode refuses to run when the predicted target is >= 95% of the source
  bitrate, with an explicit reason shown in the UI.
- Encoder settings: VBR everywhere (CBR is gone), `setMaxBFrames(2)` for
  `QUALITY` on API 29+ with a single retry without B-frames if configure fails.
  MediaTek devices still get VBR by default on CAP/RATIO.
- CQ was evaluated and rejected: the device's `c2.qti.hevc.encoder.cq` is limited
  to 512×512 and has no HDR support, and media3 1.11
  `VideoEncoderSettings.setBitrateMode()` only accepts VBR/CBR. CQ would require
  a custom MediaCodec pipeline.

### 3. HDR / 10-bit guard (`compression/EncoderCapability.kt`)

- Picks only encoders that advertise `hdr-editing` when the source is HDR;
  otherwise it **refuses** instead of silently producing 8-bit.
- If the selected encoder is 8-bit for a 10-bit source, the result is rejected
  before the swap.
- The source `colr` box is preserved by `Mp4TimePatcher`; the UI shows a warning
  when a tone-map fallback was requested by the user.
- No resolution downgrade is applied to make an encode succeed.

### 4. Batch fixes

- Results use the sum of all original sizes (`totalOriginalSizeBatch`), not the
  first item, fixing the "compressed file is larger than original" false alarm.
- A per-item `SKIP`/`FAILED` never aborts the rest of the queue and is reported
  with its reason on the result screen.
- The result screen no longer invents "larger than original" when `error == null`.
- Codec errors are reduced to a readable sentence instead of dumping the whole
  `CodecInfo{...}` on the failure screen.
- Sharing an in-place result now attaches `ClipData` to the share intent so the
  system chooser can render its preview without a `FileProvider` permission
  denial.

### 5. Audio

- If the source is AAC and no audio change is requested, the track is passed
  through (verified bit-exact on device).
- `VolumeAudioProcessor` is only attached when volume != 1.0.
  `SonicAudioProcessor` was removed, so AAC can be remuxed instead of re-encoded.

### 6. UI fixes

- The estimate uses the source bitrate when the extractor reports none
  (`size * 8 / duration` fallback). Previously those files showed an
  audio-only estimate, e.g. "3.0 MB / -99%" in Ratio mode.
- The estimate is skip-aware: when the active mode would leave the file alone,
  it shows the original size, "No change", and a reason such as
  "No change - ratio gives no gain over the source".
- The Mbps line follows the active mode (cap / ratio / quality / target size)
  instead of always showing the legacy target-size bitrate.
- RATIO has no arbitrary HEVC floor; the chosen percentage is used as-is.
- Quality bpp follows the **output** codec: selecting H.264 raises the target,
  selecting HEVC lowers it. HDR / 10-bit sources force HEVC and disable the
  H.264 chip with an explicit note.
- The HDR switch is now "Keep 10-bit HDR" (on by default) with an explicit
  on/off explanation, instead of an imperative "Force SDR" label.
- The in-place card no longer repeats "Original 1920x1080 • ..." on the right;
  the right column is consistently end-aligned.
- The four bitrate-mode chips wrap onto two rows instead of clipping "Target size".
- In in-place mode the Presets tab explains that resolution/frame rate are kept
  and disables the quality preset cards, so the old presets no longer look like
  a second, conflicting bitrate control.

### 7. Screen-off encoding

The foreground service holds a `PARTIAL_WAKE_LOCK` (`utils/WakeGuard.kt`) while a
compression runs. Without it, on the test device (HyperOS, Snapdragon 8 Elite) an
encode started with the screen off stalls after roughly 2 MB of output and only
resumes when the display wakes. With the wakelock, a 12-minute 1080p source
encodes in ~87 seconds with the screen off and the device dozing.

The wakelock is released when the run finishes, fails, is cancelled, or the
service is destroyed. It keeps the CPU awake; it does not keep the display on.

## Verified on device

Honor 24129PN74C (Snapdragon 8 Elite, Android 16 / API 36), debug build:

| Case | Result |
| --- | --- |
| 1080p HLG 10-bit, 249 MB / 126 s | 157.7 MB, Main10 HLG bt2020 preserved, creation_time identical, audio AAC MD5 identical, mtime `1795958204544884184` ns preserved |
| Re-run same file (CAP) | skipped: 10.0 Mbps <= 12.5 Mbps cap, file untouched |
| Batch of 3 × 19.8 MB H.264 | all 3 replaced to 8.1 MB, nanosecond mtimes (`...123456789`) preserved, no false failures |
| 1080p 90° rotated HLG | replaced, display orientation preserved, `rotation=0` with portrait dimensions |
| Screen off, 12 min 1080p | 632 MB -> 454 MB in ~87 s, mtime/datetaken intact, wakelock held |
| Dolby Vision 4K | skipped with an explicit reason, file untouched |
| Screen off batch, 8 × 12 min 1080p | 8/8 replaced (632 MB -> 454 MB each) over 11 min 14 s with the display off, mtime `1737532167000000000` and datetaken/date_modified intact, wakelock released at the end |
| Final build smoke, 90° HLG | 5.6 MB -> 4.66 MB, Main10 HLG, portrait 1080x1920 with no rotation side data |
| Result screen, batch of 3 | "23.3 MB -> 16.6 MB (-28%)", in-place notice, no false failure |
| Share from result | system chooser opens with a video preview, no permission denial |
| Release build, CLI | `cli_start` on the release APK: 14.3 MB -> 6.1 MB, `autoStart=true`, no `DEBUGGABLE` flag |

## Testing hooks (debug and release)

`MainActivity` accepts these extras used by adb automation:

```bash
# once per boot / install: allow CLI auto-start
adb shell settings put global compressedge_cli 1

adb shell am start -n compressedge.joshattic.us/.MainActivity \
  -a android.intent.action.SEND -t video/mp4 \
  --eu android.intent.extra.STREAM content://media/external/video/media/<id> \
  --ez debug_start true
```

- `debug_start` (alias `cli_start`) starts the run without a UI tap.
- Honoured when the activity was launched by adb shell (uid 2000) / root (uid 0),
  or when the global `compressedge_cli` flag is 1. The flag is writable only
  with `WRITE_SECURE_SETTINGS` (adb shell); a normal app cannot set it.
  Some ROMs report `launchedFromUid = -1` inside `onCreate`, hence the flag.
  Disable with `adb shell settings put global compressedge_cli 0`.
- For batches, `-a android.intent.action.SEND_MULTIPLE` with
  `--esa android.intent.extra.STREAM "uri1,uri2,uri3"` (the app also accepts a
  String[] for this).

Force-stop the app before each adb run: an already-running instance keeps the
launcher uid and the intent is delivered to the paused instance.

## Known limits

- MP4/MOV only for in-place mode; other containers keep copy-out.
- No resume: an interrupted encode restarts the file.
- Dolby Vision profile 5/8 is not converted to HDR10; such files are skipped
  rather than tone-mapped.
- The MediaStore row id changes after a directory rescan; do not cache ids.
- Files > 4 GiB are refused for in-place MP4 patching (32-bit box offsets).
- The API 37 `google_apis_playstore` x86_64 emulator cannot run the encode path:
  both `c2.goldfish.h264.decoder` and the HEVC decoder fail at
  `queueCSDInputBuffer` (Codec2 error 14). Use a physical device for encode
  verification; the emulator is only useful for UI and permission checks.
