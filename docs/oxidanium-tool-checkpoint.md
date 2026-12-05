# Oxidanium tool lifecycle checkpoint

| Order | Checkpoint | Acceptance |
| --- | --- | --- |
| 1 | Extract the rules to common Kotlin. | A generation claims each call once. Only confirmed results with matching call identity and content can be credited to a write. Interrupted work has an unknown outcome. |
| 2 | Exercise normal chat with a synthetic HTTP peer. | Repeated proposals and duplicate form submissions open/execute once. Every distinct follow-up has its own request ID and exact set of previously submitted outputs. A failed write differs from a successful write with no response. |
| 3 | Reopen and test thread transfer. | Two cold reads preserve committed output and result status without running anything. A deleted revision can retain numeric references. Its tool answer stays deleted after transfer. |
| 4 | Freeze the development commit, reproduce the focused tests and check hosted Debug CI. | Use that SHA for the independent Windows and Android checks below. |

The Android host appends one `TOOL_RESULTS_WRITTEN` event per ordinary request that actually wrote a confirmed tool output. Its parent is the request, and its payload contains only revision-local slot numbers. It commits with the request's write status. Call IDs and answer digests used for matching stay in memory. A pinned Timeline can distinguish the instant before a write from the following observation. Provider acknowledgement remains a separate observation. Old chat revisions can retain their acknowledged status without identifying individual writes.

This candidate reads v71 packages. Packages containing the new receipt event require this candidate or later. The SQLite schema and prior event rows need no migration.

## Inspector handoff

1. On Windows at the fixed commit, run `:oxidanium:jvmTest`, the ordinary `:app:testReleaseUnitTest --tests "*NormalThreadToolDeliveryTest" --tests "*ThreadDispatchTerminalTest" --tests "*ThreadTimelineTest" --tests "*ThreadPackageTest"`, and `:app:testDebugUnitTest --tests "*RecordedOutputJourneyTest"`. The ordinary fake HTTP peer checks actual serialized bodies, including the same first answer in each of two writes.
2. Use the project's existing signing procedure for the ordinary internal arm64 Release/R8. Verify its application ID, signing certificate and upgrade version before updating the spare Redmi over the previously signed app. Keep existing chats, branches and drafts. If the certificate or package differs, stop before installing.
3. For a physical process death, use the **separate**, Internet-free Timeline QA variant and its approved signature. Follow the [streaming tool force-stop procedure](timeline-foundation.md#streaming-tool-on-device-force-stop-check) with `sample-output` and `sample-output-hold`. The success control retains five rows and a single final result. The interrupted run retains four committed rows, an unknown outcome, no end time and no delivery. Reopen twice and confirm no new turn or execution appears. A force-stop in this dedicated fixture tests the Android lifecycle; distinct HTTP write membership is verified separately above.
4. Return the fixed SHA, variant, version code, certificate match, device, cold-read observations and exceptions. Keep production accounts and existing user content out of the fixture.
