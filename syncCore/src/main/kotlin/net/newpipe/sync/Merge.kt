/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.sync

/**
 * Three-way merge, like a version control system does it: [base] is what this device and the server
 * agreed on last time, so anything missing from one side but present in [base] was deleted there,
 * and anything not in [base] was added.
 *
 * With an empty [base] (first sync) nothing counts as deleted and the result is the union.
 */
fun mergeProfiles(base: SyncProfile, local: SyncProfile, remote: SyncProfile): SyncProfile =
    SyncProfile(
        subscriptions = mergeKeyed(
            base.subscriptions,
            local.subscriptions,
            remote.subscriptions,
            SyncSubscription::key
        ),
        remotePlaylists = mergeKeyed(
            base.remotePlaylists,
            local.remotePlaylists,
            remote.remotePlaylists,
            SyncRemotePlaylist::key
        ),
        localPlaylists = mergeLocalPlaylists(
            base.localPlaylists,
            local.localPlaylists,
            remote.localPlaylists
        )
    )

/**
 * Names and images are refreshed by every device on its own, so for items known to both sides the
 * server's copy is kept. Otherwise devices would keep overwriting each other's thumbnails.
 */
private fun <T, K> mergeKeyed(base: List<T>, local: List<T>, remote: List<T>, key: (T) -> K): List<T> {
    val inBase = base.mapTo(HashSet(), key)
    val inLocal = local.mapTo(HashSet(), key)
    val inRemote = remote.mapTo(HashSet(), key)

    val result = LinkedHashMap<K, T>()
    remote.filter { key(it) in inLocal || key(it) !in inBase }.forEach { result[key(it)] = it }
    local.filter { key(it) !in inRemote && key(it) !in inBase }.forEach { result[key(it)] = it }
    return result.values.toList()
}

private fun mergeLocalPlaylists(
    base: List<SyncLocalPlaylist>,
    local: List<SyncLocalPlaylist>,
    remote: List<SyncLocalPlaylist>
): List<SyncLocalPlaylist> {
    val baseById = base.associateBy { it.id }
    val localById = local.associateBy { it.id }
    val remoteById = remote.associateBy { it.id }

    return (remoteById.keys + localById.keys).mapNotNull { id ->
        val b = baseById[id]
        val l = localById[id]
        val r = remoteById[id]
        when {
            l != null && r != null -> SyncLocalPlaylist(
                id = id,
                name = if (b != null && l.name == b.name) r.name else l.name,
                streams = mergeStreams(b?.streams.orEmpty(), l.streams, r.streams)
            )

            // Deleted on one side. If the other side changed it meanwhile, keep it: a playlist that
            // reappears is easier to fix than one that is lost.
            else -> (l ?: r)!!.takeIf { b == null || !it.hasSameContentAs(b) }
        }
    }
}

private fun SyncLocalPlaylist.hasSameContentAs(other: SyncLocalPlaylist) =
    name == other.name && streams.map { it.key } == other.streams.map { it.key }

/** A stream may be in a playlist several times, so entries are told apart by occurrence. */
private data class EntryKey(val stream: ItemKey, val occurrence: Int)

private fun List<SyncStream>.toEntries(): LinkedHashMap<EntryKey, SyncStream> {
    val seen = HashMap<ItemKey, Int>()
    return associateByTo(LinkedHashMap(size)) { stream ->
        val occurrence = seen.getOrDefault(stream.key, 0)
        seen[stream.key] = occurrence + 1
        EntryKey(stream.key, occurrence)
    }
}

internal fun mergeStreams(
    base: List<SyncStream>,
    local: List<SyncStream>,
    remote: List<SyncStream>
): List<SyncStream> {
    val b = base.toEntries()
    val l = local.toEntries()
    val r = remote.toEntries()

    fun survives(key: EntryKey) = (key in l && key in r) || key !in b

    val localReordered = l.keys.filter { it in b } != b.keys.filter { it in l }
    val (leading, following) = if (localReordered) l to r else r to l

    val order = leading.keys.filterTo(ArrayList(), ::survives)
    // Put the other side's additions behind the entry they were added after.
    var previous: EntryKey? = null
    for (key in following.keys) {
        if (!survives(key)) continue
        if (key !in leading) {
            order.add(if (previous == null) 0 else order.indexOf(previous) + 1, key)
        }
        previous = key
    }
    return order.map { r[it] ?: l.getValue(it) }
}
