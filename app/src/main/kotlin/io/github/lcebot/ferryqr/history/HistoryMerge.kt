package io.github.lcebot.ferryqr.history

/**
 * [local], the history on this phone, with [imported], the entries of a history file, merged in,
 * newest first, before the store holds it to its limits. Entries are matched by [HistoryEntry.key],
 * and of the same content found twice in the file, the first counts.
 *
 * Content on both sides was last scanned at the later of the two times, in the format of that scan,
 * and is a favorite where either side has it as one. What the user set on it here wins: its name,
 * and as a favorite, when and where it became one. Shortcuts belong to this phone's launcher, so a
 * shortcut is never taken from the file. Favorites the file brings, whether new or local entries that
 * become favorites, come after every local favorite, in the order the file shows them.
 */
internal fun mergeHistory(local: List<HistoryEntry>, imported: List<HistoryEntry>): List<HistoryEntry> {
    val file = imported.distinctBy { it.key }
    val fileByKey = file.associateBy { it.key }
    val localKeys = local.mapTo(HashSet()) { it.key }
    val merged = local.map { mine ->
        val theirs = fileByKey[mine.key] ?: return@map mine
        val newer = if (theirs.time > mine.time) theirs else mine
        mine.copy(
            format = newer.format,
            time = newer.time,
            label = mine.label ?: theirs.label,
            favoritedAt = if (mine.favorite) mine.favoritedAt else theirs.favoritedAt,
            favoriteRank = if (mine.favorite) mine.favoriteRank else theirs.favoriteRank,
        )
    } + file.filter { it.key !in localKeys }.map { it.copy(shortcut = false) }

    // The favorites the file brings, in the file's order, each ranked past the last local favorite.
    val localFavorites = local.filter { it.favorite }
    val favoriteKeys = localFavorites.mapTo(HashSet()) { it.key }
    val after = (localFavorites.maxOfOrNull { it.favoriteRank } ?: -1) + 1
    val ranks = HistoryStore.favoritesOf(file)
        .filter { it.key !in favoriteKeys }
        .withIndex()
        .associate { (index, entry) -> entry.key to after + index }
    return merged
        .map { entry -> ranks[entry.key]?.let { entry.copy(favoriteRank = it) } ?: entry }
        .sortedByDescending { it.time }
}
