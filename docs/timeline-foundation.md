# Thread Timeline format 1

The offline entry points are `ThreadTimeline.create(parent, threadId, settings)` and
`open(directory)`. The caller supplies a trusted, app-owned root. The application
does not open this format on startup. The live history, backup and transport paths
are independent of this checkpoint.

| Location inside a thread | Contents |
| --- | --- |
| `manifest.json` | Format, immutable thread ID, initial settings revision. Opening checks these against the database. |
| `settings/<sha256>.json` | Immutable assistant, provider and model references. A settings change takes effect at its recorded sequence. |
| `timeline.db` | Event journal, ordered input references, content-addressed text chunks and a separate provider payload table. |
| `assets/<sha256>` | App-owned bytes explicitly supplied for this thread. An asset event links them to an input. |

## Recording and reading

- One SQLite transaction commits a batch. The local event ID and sequence are distinct.
  Turn numbers are absolute within the thread. Numbered children count from one
  under their parent. A generation identifies a reply version, a request identifies
  a logical send, and an attempt identifies a transport attempt. A dispatch freezes
  the settings and ordered input slices used on that send. One attempt can bind
  several provider responses. A reconnect can bind the same response again.
- Each input (including a steer) establishes a display boundary inside its generation.
  Chat pairs stream item beginnings with endings by response and item identity.
  Reliable source event IDs are scoped to the response. Equivalent redeliveries
  reuse the original sequence. Conflicting identities or missing parents reject the
  whole batch. The producer can retry after recording a missing parent. An item
  ending can arrive ahead of its beginning. Startup appends nothing.
- A recovery observation can record an interruption with an unknown end time. Wall
  observation time, recorded end time and monotonic clock run are distinct.
  A later provider terminal supersedes a local inference in the current view.
- Tool proposals, executions, confirmed or unknown results, and delivery are separate.
  A producer may flush decoded, display-safe output in batches up to 64 KiB per chunk.
  stdout and stderr share an absolute chunk sequence per execution. Readers page the
  committed chunks. Unflushed tails may be lost. A chunk cannot be used as a request
  input. Only a confirmed result can be delivered; the exact model slice can differ
  from the complete local output. Replay has no executor, transport or effect callbacks.
- Submitted, accepted and applied steers retain the original turn and generation.
  Application needs a matching dispatched input or explicit provider evidence tied
  to a response. An unapplied steer cannot enter a later generation's dispatch.
- Compaction production and application are independent facts. The cursor points to
  an event. Opaque reuse requires matching provider, model and explicit compatibility
  context. Compatibility context is a caller-established reference to the compatible
  prefix/session; an absent value gives no permission to reuse. Generic projections
  never read the provider blob. Adapters must supply display-safe output and
  non-secret identifiers. This store has no raw frame, auth header or credential API.
- Capture `watermark()` once for a read. Turn pages seek by opening sequence, chat
  and event pages by event sequence, and dispatch inputs by ordinal. An open reader
  sees committed records. The SQL indexes are rebuildable from immutable data.
  The default page size is a query parameter and does not bound model input.

## Portable copy and render acceptance

The offline copy fixture closes all writers and readers first, copies one thread
directory, then opens and checks it at the same watermark. A production backup of
an active thread would require a consistent SQLite snapshot and pinned versions
of all referenced files. The fixture does not export an active database, global
settings, workspace trees, account data or credentials.

The pure rail geometry takes that turn's measured interval and its card's current
rendered height. Only comparable monotonic times are used. A gap is unassigned.
Missing times, incompatible clocks and overlapping phases have explicit results.
Each card colors its portion of one continuous vertical rail using that card's
current height during expansion and collapse. A neutral connector crosses the
inter-card spacing without assigning the gap a duration. Short white horizontal
markers are drawn across the rail. One solid opening marker
precedes the first turn. Each turn owns one closing marker, including the last.
A completed turn's closing marker is solid; an incomplete turn's is dashed.
Markers have no duration.

The private debug activity `SyntheticTimelinePreviewActivity` creates three synthetic
turns in a temporary cache directory and opens a read-only connection at one committed
sequence. Both card states show the absolute turn number, local start date and time
with the UTC offset at that instant, original input and turn summary. Elapsed time
uses comparable monotonic turn endpoints and displays hundredths of a second,
adding minutes and hours as needed after rounding.
The count covers recorded reasoning, tool and reply steps, plus other recorded stream items.
In a response with named tool proposals the argument stream adds no extra step. Versions,
reconnects and later user inputs remain searchable. The chat reply version switcher
appears on multi-generation turns. Opening a turn shows the selected generation's
steps in observation order, with sequence as the tie-breaker. A later input also
appears on another generation when a recorded dispatch in the same turn explicitly
references it. Search can reveal any recorded version. Paging retains the local
selection, and browsing leaves the recorded selection intact. The summary and rail
continue to describe the whole turn. Format 1 does not record a token receipt, so the
preview shows an em dash. Paging, search and card expansion share the same snapshot.
The activity accepts no external thread or path. The regular conversation
screen continues to use its existing history. To view the rendering offline,
set `HYDRION_TIMELINE_PREVIEW_DIR` to an existing directory and run
`:app:testDebugUnitTest --tests '*StoredTimelinePreviewTest'`. The test saves the
three native frames in `hydrion-timeline-sqlite-preview.png`. They show the same
middle turn folded, expanded on its first version and expanded on its second version.
[Open the native Android test frames](previews/hydrion-timeline-sqlite-preview.png).

The preview independently follows the persistent three-row header and the step list
of DSH Go's [session turn card](https://github.com/ccch1mneyyy/dsh-go/blob/a02c179e6372327b3a12709da259f54237b11d1b/app/lib/ui/session/session_detail_page.dart#L893)
and [trajectory rows](https://github.com/ccch1mneyyy/dsh-go/blob/a02c179e6372327b3a12709da259f54237b11d1b/app/lib/ui/chat/trajectory_sheet.dart#L487).

Run the Timeline unit tests with `:app:testDebugUnitTest --tests 'io.hydrion.hub.timeline.*'`.
Set `HYDRION_TIMELINE_SCALE=true` to include the 25,000-turn / 50,000-message
native SQLite fixture.

## Source comparisons

Kelivo v1.3.8 keeps stdout and stderr distinct in its run registry and updates the
detail view while the run is active. Its local database snapshot prepares and
publishes an archive with a separate asset policy. This format independently
records output chunks per execution and includes only explicitly imported assets
of the copied thread. [Run registry](https://github.com/Chevey339/kelivo/blob/885be3b2e414f5d3a89c3d462d9d6143d99ee2ab/lib/core/services/workspace/tool_run_registry.dart#L73)
and [local snapshots](https://github.com/Chevey339/kelivo/blob/885be3b2e414f5d3a89c3d462d9d6143d99ee2ab/lib/core/services/backup/local_snapshot_service.dart#L199).

Codex CLI distinguishes queued recording from a completed flush, reads durable
records on restart, and filters persistence by record type. Here the observable
boundary is a committed SQLite transaction. Restart reads its facts without
dispatching tools or inferring a completion time. [Recorder and recovery](https://github.com/openai/codex/blob/3d86e43b075adeba2193ec5c22ac92f55afd82e6/codex-rs/rollout/src/recorder.rs#L1139)
and [record policy](https://github.com/openai/codex/blob/3d86e43b075adeba2193ec5c22ac92f55afd82e6/codex-rs/rollout/src/policy.rs#L23).
