package io.github.sodarx.biliplay.core

/**
 * Single songs and long mixes are separate listening lanes. A song is long when it runs over
 * [LengthFilter.SHORT_MAX] (6 min); unknown length counts as a single, like the length filter.
 */
object Lanes {
    fun isLong(track: Track) = track.duration > LengthFilter.SHORT_MAX

    fun singles(tracks: List<Track>) = tracks.filterNot(::isLong)

    fun mixes(tracks: List<Track>) = tracks.filter(::isLong)

    /**
     * The queue for playing [selected] out of [list]: only songs of its own lane, in the original
     * order, so next / auto-continue / shuffle never jump from a single into a 2-hour mix.
     */
    fun queueFor(selected: Track, list: List<Track>): List<Track> {
        val long = isLong(selected)
        val queue = list.filter { it.key == selected.key || isLong(it) == long }
        return if (queue.any { it.key == selected.key }) queue else listOf(selected) + queue
    }
}
