# Popular release discovery

The optional release watcher collects metadata, ranks recent recordings and hands eligible
tracks to the existing acquisition/Vault publisher. It does not create likes, play events or
recommendation feedback. It runs in the acquisition bridge; the normal CPU worker does not
claim its downloads. No database migration is required.

## Sources and evidence

| Source | What is collected | Configuration |
| --- | --- | --- |
| Apple Music RSS | Song charts for the configured countries and reported release dates | Public |
| ListenBrainz | Weekly sitewide recording chart and fresh releases | Public; album expansion uses MusicBrainz |
| MusicBrainz | Recent recordings, first release dates, durations, MBIDs and ISRCs | Public; respectful User-Agent and at most one request per 1.1 seconds |
| Deezer | Global chart and individual track metadata | Public endpoint; availability depends on the service |
| Last.fm | Global top tracks | `AUTPLAY_RELEASE_LASTFM_API_KEY` |
| Spotify | New-release albums, or albums by explicitly configured artist IDs | `AUTPLAY_RELEASE_SPOTIFY_CLIENT_ID`, `AUTPLAY_RELEASE_SPOTIFY_CLIENT_SECRET` |
| Chartmetric | Apple Music charts enriched with track identifiers | `AUTPLAY_RELEASE_CHARTMETRIC_REFRESH_TOKEN`, API entitlement |
| [Zvyki](https://zvyki.com/) | Visible top tracks and durations | `zvyki` |
| [Zvukofon](https://muz.zvukofon.com/) | Visible chart entries and durations | `zvukofon` |
| [LightAudio](https://lightaudio.ru/) | Weekly chart on [the current landing page](https://web.ligaudio.ru/) | `lightaudio` |
| [MorsMusic](https://ruo.morsmusic.org/) | Popular tracks and durations | `morsmusic` |

The four HTML readers request only fixed public landing pages and ignore media links.
A chart rank supplies popularity evidence. Confirm the recording and release date separately.
An existing explicit `sources` array must include the new keys to collect these charts.
A changed layout or non-HTML response is reported as `schema_invalid`.

The [acquisition agent](SHARED_ACQUISITION.md#прямой-http-поиск) handles direct search
and audio transfer separately for the same four sites. Enabling a chart reader does
not grant download permission. The agent checks source permissions before searching.

Each credential can instead be supplied through the same name with `_FILE` appended.
Do not set both forms. Keep secrets out of TOML and Git. Reports contain stable error codes,
not request URLs, credentials or provider response bodies.

Spotify's new-releases endpoint is deprecated and access depends on the application's access
mode. Set `spotify_artist_ids` to browse selected artists instead. Catalog order is not a
popularity rank. Spotify-only or MusicBrainz-only records therefore remain metadata candidates
until a chart confirms popularity. Chartmetric's Apple chart and the Apple feed are counted as
one popularity origin, including across different countries.

Default policy: scan every 12 hours, a 30-day inclusive release window, at most 20 new jobs per
owner per UTC day. Ranking sums `1 / log2(rank + 1)` over independent chart origins, taking the
best rank per origin. This is a chart-based heuristic, not a worldwide popularity statistic or
a measured growth score. Source limits deliberately bound coverage; the scan is not a complete
global release catalog. ListenBrainz fresh releases are read in weekly windows to keep response
sizes bounded, with at most ten release expansions per scan.

The default `require_first_release=true` needs an exact first release date. An old recording
on a new compilation stays old. Partial dates are not completed with invented days. Unverified,
future, ambiguous or undated recordings stay out of the download queue. Disabling this setting
accepts the source's exact edition date when the first date is unavailable and can admit
reissues; the report records the evidence used.

## Inspect metadata first

Run from the repository root using the repository's pinned uv/Python versions:

```bash
uv sync --project server --frozen
uv run --project server --frozen python -m autplay.entrypoints.release_sources \
  --config config/popular-releases.example.toml --check-config
uv run --project server --frozen python -m autplay.entrypoints.release_sources \
  --config config/popular-releases.example.toml
```

The first command validates configuration without network access. The second prints a JSON
report without connecting to a database or downloading audio, even if the config enables
automatic downloads. Exit codes: 0 when candidates are returned (or config is valid), 1 when
no candidates were returned, 2 for invalid configuration. A successful exit alone does not
mean every source succeeded; inspect `sources` and each candidate's `decision`.

Common decisions include `eligible`, `first_release_unverified`, `outside_release_window`,
`future_release`, `popularity_unverified` and `insufficient_match_evidence`. A chart signal shared
by incompatible recordings is reported as `recording_ambiguous`. The standalone metadata report and legacy
route require an active source link and can report `source_recording_unverified`.
The [shared queue](SHARED_ACQUISITION.md) can route an eligible verified recording
without a YouTube link. A missing agent or source authorization blocks that route. Common source states include `missing_credentials`, `access_denied`,
`rate_limited`, `partial`, `cooldown` and `ok`.
An outage in one source preserves results from the others. Request and response limits apply,
and a provider's Retry-After cooldown survives bridge restarts.

## Connect the existing bridge

Copy the example to the operator's private configuration directory and set `auto_download=true`
after reviewing the report. Add the option to the existing bridge invocation:

```bash
uv run --project server --frozen python tools/acquisition_vault_bridge.py \
  --root /srv/autplay/completed \
  --state /srv/autplay/bridge-state \
  --owner OWNER_UUID \
  --popular-releases-config /etc/autplay/popular-releases.toml
```

The existing bridge owner/device authorization, database/Vault environment, enabled internet
music setting, enabled `autplay.server-catalog` provider and acquisition credentials still
apply. Use the already provisioned bridge device; the flag does not create authority or
enable internet downloads by itself. The `--once` bridge mode does not start background scans.

The report is written atomically to `STATE/popular-releases/report.json`, including source
health, ranked candidates, queue decisions and the next scan time. No new public HTTP endpoint
or application screen is introduced. A changed config is picked up by the next scanner tick
(normally within 60 seconds). The scanner reads the settings again before enqueue.
Setting `auto_download=false` stops new claims once the worker reads it. Downloads
already in progress can finish.

Enqueue and the daily budget share a PostgreSQL transaction and an owner lock. Compatible
verified jobs suppress repeats when enrichment adds ISRCs or chart ranks later. A legacy job
without source recording evidence ends without downloading. A subsequent scan can queue a
verified replacement. The UTC budget still counts previously queued jobs for the current day.

The scanner reads the selected MusicBrainz recording's active streaming links. On the legacy path a YouTube
Music search candidate must match one of those source IDs, the full title and artist credit,
and the duration within two seconds. A known Explicit or Clean flag must also agree.
Competing candidates stay queued for neither version. Existing published Vault recordings
are matched by MusicBrainz recording ID. The publisher validates the acquired audio and
checks committed publication through the existing path. The source link is catalogue evidence.
Expired candidates are checked against the current release window before acquisition.
Release jobs have their own owner-scoped worker and run after preservation and playlist work.

## Validation

```bash
uv run --project server --frozen pytest -q \
  server/tests/test_popular_releases.py \
  server/tests/test_popular_release_sources.py \
  server/tests/test_popular_release_queue.py \
  server/tests/test_internet_music_provider.py \
  server/tests/test_music_discovery.py \
  tests/tools/test_acquisition_bridge_metadata.py
```

`server/tests/postgresql/test_popular_release_queue.py` additionally checks concurrent scans
and enrichment replay against PostgreSQL. Run it with the guarded disposable database fixture
(`AUTPLAY_TEST_DATABASE_URL`), or run the repository's Docker-based `bash scripts/check.sh
--server-only` suite. Stubbed unit tests are not proof of PostgreSQL locking or end-to-end audio
publication. A live deployment check also needs the operator's real provider credentials.

Run the source and queue tests alongside the PostgreSQL test. They cover conflicting
editions, missing source links, legacy jobs, a provider cooldown across restart,
Last.fm logging, and the body-size limit on Windows. Confirm current live provider
availability before enabling automatic downloads.

Primary API reference links:

- [Apple RSS builder](https://rss.marketingtools.apple.com/)
- [ListenBrainz statistics](https://listenbrainz.readthedocs.io/en/latest/users/api/statistics.html)
- [ListenBrainz fresh releases](https://listenbrainz.readthedocs.io/en/latest/users/api/misc.html)
- [MusicBrainz recording search](https://musicbrainz.org/doc/Development/XML_Web_Service/Version_2/Search#Recording)
- [Deezer track metadata](https://developers.deezer.com/api/track)
- [Last.fm top tracks](https://www.last.fm/api/show/chart.getTopTracks)
- [Spotify new releases](https://developer.spotify.com/documentation/web-api/reference/get-new-releases)
- [Spotify artist albums](https://developer.spotify.com/documentation/web-api/reference/get-an-artists-albums)
- [Chartmetric Apple track charts](https://apidocs.chartmetric.com/reference/tag/charts/get/api/charts/applemusic/tracks)
