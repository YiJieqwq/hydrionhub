package io.hydrion.hub.model

/** Version 1 is a ZIP of logical records. Numbers use big-endian encoding, text is UTF-8,
 * and the manifest contains a SHA-256 digest for each payload entry. */
internal const val THREAD_PACKAGE_FORMAT = "hydrion.thread"
internal const val THREAD_PACKAGE_VERSION = 1

/** Source-column order is explicit even for optional tables. SQL and paths never come from an archive. */
internal val threadRowColumns = linkedMapOf(
    "thread_meta" to "thread initial_settings",
    "text_body" to "hash",
    "text_chunk" to "hash part bytes",
    "provider_body" to "hash body",
    "evt" to "seq eid kind turn gen parent subject ordinal observed origin clock_run elapsed source_event data",
    "sent_ref" to "dispatch pos event_id text_hash opaque_hash asset_hash",
    "evt_alias" to "alias canonical",
    "delivery_key" to "response source_key canonical",
    "saved_part" to "owner part bytes",
    "chat_revision" to "source slot position version selected turn_id",
    "chat_source" to "source event deleted",
    "chat_input_ref" to "request position source",
    "chat_fork_turn" to "number turn",
    "chat_fork_source" to "source",
    "capture_owner" to "turn pid incarnation",
    "capture_piece" to "seq turn item bytes",
).mapValues { it.value.split(' ') }

internal data class ThreadPackageTable(val name: String, val columns: List<String>) {
    val path = "rows/$name"
}
