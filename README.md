# TeslaCam Evidence

JDK 21 command-line tool that batch-processes a Tesla Model 3 `TeslaCam` folder for evidence review.

For every `SavedClips` and `SentryClips` event, it:

1. Reads the **Jump To Event** timestamp from `event.json`
2. Cuts a **10-second** clip from the front camera (`*-front.mp4`), centered on that timestamp
3. Writes **10 JPEG screenshots** from that clip
4. Burns the **wall-clock recording time** into the clip and the JPEGs
5. Writes a `manifest.json` with source offsets, recording times, and SHA-256 hashes

`RecentClips` is the rolling drive buffer. Those files have no event timestamp, so the tool counts them and leaves them unchanged.

## Is this a good multi-threading use case?

Yes, as a **bounded** batch. Each event is independent: find the front clip, cut 10 seconds, write 10 JPEGs. That work is dominated by disk reads and `ffmpeg` decode/encode, so several events can run at once.

Do not start one thread, or one `ffmpeg` process, per file. A day of driving can leave about 2,000 MP4 files, and most of those are one-minute camera segments rather than separate events. The useful parallel unit is the event folder. Unbounded `ffmpeg` jobs will fight over the SSD or USB disk, and each `ffmpeg` process already uses multiple codec threads.

This tool uses JDK 21 virtual threads to schedule one task per event, and a semaphore so only `--workers` `ffmpeg` jobs run at the same time. When more than one worker is active, each `ffmpeg` process is limited to 2 threads unless you set `--ffmpeg-threads`.

On an M4 Pro MacBook Pro, start with `--workers 6` when the TeslaCam folder is on the internal SSD. Drop to `--workers 2` or `--workers 3` if the footage is still on a USB stick. Raise the worker count only if Activity Monitor shows spare CPU and the disk is not saturated.

Java threads do not by themselves use the Mac media engine. The speedup comes from overlapping independent `ffmpeg` jobs, not from rewriting the H.264 decoder in Java.

## Requirements

- JDK 21
- `ffmpeg` and `ffprobe` on your `PATH`
- Maven, to build

On macOS:

```bash
brew install openjdk@21 ffmpeg maven
```

## Build

```bash
mvn -q package
```

The runnable jar is `target/teslacam-evidence-1.0.0.jar`.

## Run

Point the tool at the `TeslaCam` folder copied from the car:

```bash
java -jar target/teslacam-evidence-1.0.0.jar /path/to/TeslaCam \
  --output ./teslacam-evidence \
  --workers 6
```

You can also pass `SavedClips`, `SentryClips`, or a single event folder.

Preview the scan without cutting video:

```bash
java -jar target/teslacam-evidence-1.0.0.jar /path/to/TeslaCam --dry-run
```

Browse an exported folder in a column view. The first column is the parent folder (`SavedClips` or `SentryClips`), and the second is the event folder:

```bash
java -jar target/teslacam-evidence-1.0.0.jar browse ./teslacam-evidence
```

That opens `http://127.0.0.1:4173/`. The page is plain HTML, CSS, and JavaScript served by the same jar.

## Output

```text
teslacam-evidence/
  SavedClips/
    2026-03-25_14-20-38/
      event-front-10s.mp4
      frame-01.jpg
      ...
      frame-10.jpg
      manifest.json
  SentryClips/
    ...
```

The 10-second window is 5 seconds before the event through 5 seconds after it. If the event sits near the start or end of the saved footage, the clip is shortened to the frames that exist. If the window crosses a one-minute file boundary, the tool joins the neighboring `*-front.mp4` segments and skips any overlapping lead-in.

Each exported frame shows the recording time in the lower-left corner, formatted as `yyyy-MM-dd HH:mm:ss`. That time is the start encoded in the original `*-front.mp4` filename plus the elapsed playback inside that source segment. When the 10-second window crosses a file boundary, the overlay follows whichever source clip the current frame came from. Screenshots are taken from the timestamped clip at the midpoint of each tenth, so the JPEGs carry the same overlay.

`manifest.json` records the overlay format, each source piece's filename start and recording start, and each screenshot's recording time, source file, and source offset.

## Tests

```bash
mvn -q test
```
