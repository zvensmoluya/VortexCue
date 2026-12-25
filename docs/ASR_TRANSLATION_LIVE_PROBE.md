# ASR / Translation Live Probe

This is an opt-in host-side smoke test for the real ASR and translation providers. It reuses the
production `SyncTextConnectionTester`, provider adapters, request budgets, prompt assets, and
response validators. It is not a prompt-quality benchmark and it does not exercise Android media
lifecycle behavior.

## Configure

Copy `.env.example` to an ignored `.env.local`, or export the variables directly in the shell. The
probe reads `.env.local`/`.env` from the repository root for local convenience; environment variables
take precedence over file values.
Do not put credentials in `BuildConfig`, the Android manifest, source files, or committed files.

At least one provider key is required when the probe is enabled:

- `VORTEX_LIVE_ASR_API_KEY` runs the short bundled English ASR fixture;
- `VORTEX_LIVE_TRANSLATION_API_KEY`, `VORTEX_LIVE_TRANSLATION_ENDPOINT`, and
  `VORTEX_LIVE_TRANSLATION_MODEL` run the two-cue translation probe.

`VORTEX_LIVE_TEST` must equal `1`. The probe is skipped otherwise, so normal unit tests never spend
money or require network access.

`VORTEX_LIVE_ASR_PROFILE` selects the production model adapter. OpenRouter currently accepts
`OpenRouterWhisperV1` (the default), `OpenRouterQwen3Asr17BV1`, `OpenRouterMaiTranscribe25V1`,
`OpenRouterVoxtralMini31V1`, `OpenRouterVoxtralSmall31V1` and `OpenRouterScribeV3V1`.
Use the profile name exactly. Unknown names, including model slugs, fall back to Whisper.

For an official OpenRouter ASR endpoint, use `VORTEX_LIVE_ASR_PROVIDER` to pin a
`provider_slug` from the [transcription catalogue](https://openrouter.ai/api/v1/audio/transcriptions/models).
For example, `deepinfra/us` is a route for `OpenRouterQwen3Asr17BV1`. Both the bundled
probe and the media test use `provider.only` by default when a slug is supplied.
Set `VORTEX_LIVE_ASR_ALLOW_FALLBACKS=1` to use `provider.order` instead. An empty slug
keeps automatic routing. A requested route and a provider reported in the response
are recorded separately in the media report.

## Run on Windows

```powershell
$env:VORTEX_LIVE_TEST="1"
$env:VORTEX_LIVE_ASR_API_KEY="..."
$env:VORTEX_LIVE_TRANSLATION_API_KEY="..."
$env:VORTEX_LIVE_TRANSLATION_ENDPOINT="https://..."
$env:VORTEX_LIVE_TRANSLATION_MODEL="..."

.\gradlew.bat :app:testDebugUnitTest --tests "*LiveProviderSmokeTest"
```

The test only asserts provider contract and orchestration invariants: usable timestamped ASR
output, strict translation cue validation, policy asset integrity, and successful completion
through the production gateway. It does not score translation style.

## Run the source-preparation contract

`LiveSourcePreparationTest` makes one paid request using the translation provider configuration
above and the production `Low` reasoning setting. The input is a short Japanese transcript. The
probe checks that local rules remove the marked `*Sigh*` and `*Humming*` events, the model drops
an unrelated closing phrase, and every other cue retains its text, ID and timing.

```powershell
$env:VORTEX_LIVE_TEST="1"
.\gradlew.bat :app:testDebugUnitTest --tests "*LiveSourcePreparationTest"
```

All three preparation probes compact long ASR repetitions locally and number the cues from 1.
They send the ordered text and flags without timestamps or persistent IDs. The model returns a
JSON object containing only a `patches` array. An unchanged transcript uses `{"patches":[]}`.
The parser maps each integer `cue_id` back to a stable ID before applying `DROP` or `REPLACE`.
The probes disable network retries for preparation and fail on a rejected request or invalid response.

### Check an exported ASR transcript

With `VORTEX_LIVE_TEST=1` and `VORTEX_LIVE_SOURCE_SRT` set, select **one** of the following paid
tests using the Gradle filter above. Each sends the full transcript to the translation provider.
Use only text approved for upload. `VORTEX_LIVE_SOURCE_REASONING` controls preparation for these
two tests and defaults to `Low`.

- `LiveRealSourcePreparationTest` checks corrections only. It saves the raw response and a report
  with applied edits, unchanged suspicious phrases and provider usage.
- `LiveRealFullPipelineTest` also translates the prepared cues with reasoning off. It checks cue
  alignment and saves a bilingual SRT and a report with batch counts, repairs and usage by stage.
  Translation retries and repairs share the request budget of twice the initial batch count plus two.

Both reports count cues with locally compacted repetitions. The files under
`app/build/reports/live-provider/` may contain private text. Keep them out of Git.

Android device testing remains necessary for media URI access, audio extraction, Room recovery,
network consent, background execution, and process restart behavior.

## Run a local media excerpt

`LiveMediaPipelineTest` exercises a representative local excerpt through real ASR, timeline merging,
translation batch planning, the production prompts, and strict response validation. The full pipeline
requires both provider configurations plus `ffmpeg` on `PATH` (or `VORTEX_LIVE_FFMPEG` pointing to the executable).
Set `VORTEX_LIVE_MEDIA_ASR_ONLY=1` to stop after stitching. In this mode only the ASR key is needed.

Set `VORTEX_LIVE_MEDIA_TEST=1` and `VORTEX_LIVE_MEDIA_FILE` to one local audio file. The separate
media switch prevents a saved path from making normal provider smoke runs upload a long excerpt.
The optional start and duration values default to the first 225 seconds. The host test plans the
requested range with the production fixed-window planner, converts each upload window to a temporary
16 kHz mono WAV, and never uploads the original file. To exercise overlapping windows, use more than
175 seconds for MAI, Qwen3 ASR, Voxtral and Scribe, or more than 300 seconds for Whisper.

```powershell
$env:VORTEX_LIVE_MEDIA_TEST="1"
$env:VORTEX_LIVE_MEDIA_FILE="D:\media\sample.wav"
$env:VORTEX_LIVE_MEDIA_START_SECONDS="0"
$env:VORTEX_LIVE_MEDIA_DURATION_SECONDS="453.9"
$env:VORTEX_LIVE_MEDIA_SOURCE_LANGUAGE="ja"

.\gradlew.bat :app:testDebugUnitTest --tests "*LiveMediaPipelineTest"
```

The local transcript/translation comparison is written below `app/build/reports/live-provider/`,
which is excluded from Git. This host-side conversion does not replace Android decoder coverage.

For the MAI word-timestamp experiment, set `VORTEX_LIVE_ASR_PROFILE=OpenRouterMaiTranscribe25V1`
and `VORTEX_LIVE_MEDIA_ASR_ONLY=1` before running the media test. Use `--rerun` on the test task
when changing environment variables to avoid reusing Gradle's previous test result.
See the [OpenRouter ASR comparison](records/ASR_OPENROUTER_2026-12-25.md) for the fixture design and findings.
