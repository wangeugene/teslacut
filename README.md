# TeslaCam Evidence

JDK 21 command-line tool that batch-processes a Tesla Model 3 `TeslaCam` folder for evidence review.

For every `SavedClips` event, it:

1. Reads the **Jump To Event** timestamp from `event.json`
2. Cuts a clip from the front camera (`*-front.mp4`), centered on that timestamp. The default length is **15 seconds** (`--seconds`)
3. Writes **one JPEG screenshot per second** of the clip that was actually exported
4. Burns the **wall-clock recording time** into the clip and the JPEGs
5. Writes a `manifest.json` with source offsets, recording times, and SHA-256 hashes

`SentryClips` is skipped. `RecentClips` is the rolling drive buffer and has no event timestamp, so both folders are counted and left unchanged.

## Is this a good multi-threading use case?

Yes, as a **bounded** batch. Each event is independent: find the front clip, cut the requested seconds, and write one JPEG per second. That work is dominated by disk reads and `ffmpeg` decode/encode, so several events can run at once.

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

From the project folder, one command opens a menu. It rebuilds the jar when the source is newer. Choose export or browse, then press Enter to accept each default:

```bash
./teslacut
```

The same jar still accepts the full commands below.

The TeslaCam folder defaults to `~/LocalFiles/TeslaCam/`. Press Enter at the prompt to keep it, or type another path. The same override works on the command line:

```bash
java -jar target/teslacam-evidence-1.0.0.jar /path/to/TeslaCam \
  --output ./teslacam-evidence \
  --seconds 15 \
  --workers 6
```

You can also pass `SavedClips` or a single event folder.

Preview the scan without cutting video:

```bash
java -jar target/teslacam-evidence-1.0.0.jar /path/to/TeslaCam --dry-run
```

Browse an exported folder in a column view. The first column is the parent folder (`SavedClips` or `SentryClips`), and the second is the event folder:

```bash
java -jar target/teslacam-evidence-1.0.0.jar browse ./teslacam-evidence
```

That opens `http://127.0.0.1:4173/`. The page is plain HTML, CSS, and JavaScript served by the same jar. Under the screenshots, the timestamp that matches the `event.json` time is shown in red. If that exact second was not captured, the nearest screenshot's timestamp is red instead.

## Select report photos

In the browser, use the checkbox on each screenshot to save it to the event's local draft. Clicking the image still seeks the video. Green borders mark your selections and the numbers follow recording time. Uncheck one to replace it. Every change saves automatically.

Use **Drafts** to find partial selections and drafts needing attention. **Ready** shows events with exactly three verified copies. Nothing is sent to an external service.

The app stores exact JPEG copies and their source metadata under the event's `report/` directory. A fresh export leaves that directory intact. Reload the browser after an export to see the new frames. If a selected photo is no longer in the export, it appears separately. **Unchecking it deletes its saved copy**, which may be the only one left. Removing the last selection clears the draft.

The browser checks saved copies against their SHA-256 hashes. If any are missing or damaged, restore them from the matching export or remove them and choose replacements. An unreadable draft stays on disk for recovery.

## Test the Upload Manager

Run this from the project directory for a local simulation. No private adapter or credentials are needed.

```bash
./teslacut browse ./teslacam-evidence --mock-reporting --mock-fail-once 3
```

1. Check for the **Mock Mode** badge. In **Evidence Browser**, manually select three photos for each event. Selecting a third photo also preserves the matching MP4 when available.
2. Open **Upload Manager**. The manager checks the three saved JPEGs and the MP4 against their recorded hashes. Opening it also prepares older three-photo drafts if the corresponding export is still present. If the files come from different exports, use **Edit Selection** or return to the browser to choose photos from one export.
3. Expand a row and choose **Review details**. The middle photo supplies the initial time and OCR input. Changing the reference clears the plate fields. Enter details manually or confirm each optional lookup, choose a violation and save. In mock mode, lookups return synthetic results.
4. Select events and click **Upload selected**. After confirmation the queue processes each event in order, three JPEGs followed by its MP4. **Pause queue** takes effect between files. With the example flag the first new JPEG 3 fails once. The queue continues to the next event. Use **Retry** to finish only the outstanding files. Omit the flag for normal mock uploads or choose 1–4 to change the failure point.
5. After all four uploads, complete any missing fields and choose **Submit** on that event. Review the saved evidence and choose **Simulate submission**. Batch upload never submits a report.

Mock mode uses the actual local drafts and saved media. Use a separate copy of the export directory for a throwaway test. Mock and live queue states are isolated in SQLite under `~/.teslacut/`, keyed by the absolute evidence root and destination. Reopen the same folder to recover progress. A restored queue waits for **Resume**. Keep the same evidence root and account throughout a live job. An interrupted live upload requires checking the destination before retrying. An uncertain final submission stays locked to avoid duplicates.

New exports include the event's street and estimated coordinates when available. For older exports TeslaCut checks for the original matching event under the default TeslaCam folder, using the recorded event time and path. Otherwise fill in location details manually. Review the address and coordinates before submitting.

### Optional external adapter

Without the simulator or an adapter the evidence browser works independently. To enable external reporting, set `TESLACUT_REPORTING_ADAPTER` to an absolute path to a trusted Java adapter JAR outside the evidence folder, then launch the browser without mock flags. Check **Live reporting** and the destination before approving any request. The mock flag always takes precedence.

TeslaCut runs the configured JAR once per operation with a JSON object on stdin and expects one JSON object on stdout. The local `info` operation supplies the destination name, lookup provider names and available choices. `ocr` receives the reference image path and hash. `geocode` receives coordinates. `upload` receives one verified file and returns a private receipt. Only `submit` receives the four receipts and reviewed fields. Credentials stay with the adapter. Use only authorized integrations.

The manager uses `GET /api/reports` for status and `GET /api/uploads/events` for server-sent updates. Browser actions require a local session, matching origin, and current report revision. Approvals are separate for lookups, uploads, and individual submissions.

### Local report API

The browser serves these endpoints on the loopback address while it is running.

| Request | Result |
| --- | --- |
| `GET /api/catalog` | Each event includes its `id`, relative `path`, and `report` summary with `status` and `count`. |
| `GET /api/events/{id}/report` | Returns `summary`, `draft` (null until the first save), and `invalid` (hashes of missing or damaged copies). |
| `PUT /api/events/{id}/report` | Replaces the selection and returns the updated report. |
| `GET /api/reports?status=ready` | Returns a `reports` array with `eventId`, `path`, and `draft` for each verified selection of three. |

Send JSON with `Content-Type: application/json`. Use up to three distinct SHA-256 values from the event's `manifest.json` screenshots or the existing draft. An empty array clears the selection. Include the previous `draft.updatedAt` as `revision` (an empty string for a new draft) to detect concurrent changes.

```json
{"photos":["<sha256 of the selected photo>"],"revision":""}
```

If the revision is stale or a photo fails verification, the server responds with HTTP 409. Reload the report before retrying. Read saved JPEGs at `/media/{path}/report/{sha256}.jpg`, encoding each path segment separately.

## Output

```text
teslacam-evidence/
  SavedClips/
    2026-03-25_14-20-38/
      event-front.mp4
      frame-01.jpg
      ...
      frame-15.jpg
      manifest.json
      report/                 (after the first selection)
        draft.json
        <sha256>.jpg
        <sha256>.mp4          (verified video for the selection)
```

A new export first removes previously generated clips and JPEGs from the output folder. An event folder that contains only those files and its `manifest.json` is removed. Files that are not generated exports are left in place.

The window is centered on the event. `--seconds 15` is 7.5 seconds before it and 7.5 seconds after it. If the event sits near the start or end of the saved footage, the clip is shortened to the frames that exist, and the screenshot count follows that shorter length. If the window crosses a one-minute file boundary, the tool joins the neighboring `*-front.mp4` segments and skips any overlapping lead-in.

Each exported frame shows the recording time in the top-left corner, formatted as `yyyy-MM-dd HH:mm:ss`, with no background box. That time is the start encoded in the original `*-front.mp4` filename plus the elapsed playback inside that source segment. When the window crosses a file boundary, the overlay follows whichever source clip the current frame came from. Screenshots are taken from the timestamped clip at the midpoint of each second, so the JPEGs carry the same overlay.

`manifest.json` records the overlay format, each source piece's filename start and recording start, and each screenshot's recording time, source file, and source offset.

## Tests

```bash
mvn -q test
```
