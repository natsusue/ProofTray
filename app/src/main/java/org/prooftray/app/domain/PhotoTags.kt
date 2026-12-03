package org.prooftray.app.domain

import java.util.Locale

data class TagSummary(val common: Set<String>, val partial: Map<String, Int>)

private fun normalizedTags(tags: Iterable<String>): Map<String, String> = buildMap {
    for (tag in tags) {
        val trimmed = tag.trim()
        if (trimmed.isNotEmpty()) putIfAbsent(trimmed.lowercase(Locale.ROOT), trimmed)
    }
}

fun summarizeTags(photos: List<PhotoAsset>): TagSummary {
    val spellings = mutableMapOf<String, String>()
    val counts = mutableMapOf<String, Int>()
    for (photo in photos) {
        for ((key, spelling) in normalizedTags(photo.tags)) {
            spellings.putIfAbsent(key, spelling)
            counts[key] = counts.getOrDefault(key, 0) + 1
        }
    }
    val common = mutableSetOf<String>()
    val partial = mutableMapOf<String, Int>()
    for ((key, count) in counts) {
        val spelling = spellings.getValue(key)
        if (count == photos.size) common += spelling else partial[spelling] = count
    }
    return TagSummary(common, partial)
}

fun parseTagAdditions(input: String): Set<String> = normalizedTags(input.split(',', '，', '、', ';', '；')).values.toSet()

private class TagEdit(add: Set<String>, remove: Set<String>) {
    val additions = normalizedTags(add)
    // Re-entering a removed chip adds it to every photo and retains its spelling wherever it already exists.
    val removals = normalizedTags(remove).keys - additions.keys

    fun applyTo(existing: Map<String, String>): Map<String, String> {
        if (removals.none { it in existing } && additions.keys.all { it in existing }) return existing
        val result = existing.toMutableMap()
        removals.forEach(result::remove)
        for ((key, spelling) in additions) result.putIfAbsent(key, spelling)
        return result
    }
}

fun applyTagEdits(tags: Set<String>, add: Set<String>, remove: Set<String>): Set<String> =
    TagEdit(add, remove).applyTo(normalizedTags(tags)).values.toSet()

fun updatedTagRecords(photos: List<PhotoAsset>, add: Set<String>, remove: Set<String>): List<PhotoAsset> {
    val edit = TagEdit(add, remove)
    if (edit.additions.isEmpty() && edit.removals.isEmpty()) return emptyList()
    return photos.mapNotNull { photo ->
        val existing = normalizedTags(photo.tags)
        val result = edit.applyTo(existing)
        if (result == existing) null else photo.copy(tags = result.values.toSet())
    }
}
