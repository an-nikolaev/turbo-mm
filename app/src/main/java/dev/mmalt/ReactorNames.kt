package dev.mmalt

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember

internal val LocalReactorNames = compositionLocalOf { emptyMap<String, String>() }

internal fun knownReactors(ids: List<String>, timeline: Map<String, String>, people: PeopleReader?) = buildMap<String, String> {
    for (id in ids) {
        val label = timeline[id]?.takeIf { it.isNotBlank() } ?: people?.name(id)
        if (!label.isNullOrBlank()) put(id, label)
    }
}

// Resolve one selected tab only. A partial response (e.g. deleted users) need not
// block later batches, but a network failure should not start a queue of retries.
internal suspend fun PeopleReader.resolveReactors(ids: List<String>, self: String, names: MutableMap<String, String>) {
    val missing = ids.distinct().filter { it != self && it !in names && threadIdPattern.matches(it) }
    for (batch in missing.chunked(25)) {
        if (!preload(batch)) break
        names.putAll(knownReactors(batch, emptyMap(), this))
    }
}

@Composable
internal fun reactorNames(ids: List<String>): Map<String, String> {
    val people = LocalPeople.current
    val timeline = LocalReactorNames.current
    val self = LocalReactionUser.current.ifBlank { people?.directory?.selfId.orEmpty() }
    val directory = people?.directory?.names
    val names = remember(people, self, ids, timeline, directory) {
        mutableStateMapOf<String, String>().apply { putAll(knownReactors(ids, timeline, people)) }
    }
    if (people != null) LaunchedEffect(people, self, ids, timeline, directory) {
        people.resolveReactors(ids, self, names)
    }
    return names
}
