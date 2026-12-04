package com.atlassian.ctt.service

// A server ID that has no cloud mapping.
data class UnmappedId(
    val entityType: String,
    val serverId: Long,
)

/*
 * Collects the server IDs that had no cloud mapping while a block runs on the current thread.
 *
 * CTTService reports every lookup miss here. The translation services keep their behaviour (they fall
 * back to the server ID), but a caller such as the edge proxy can find out which IDs were not translated
 * and refuse the request. Outside track() nothing is recorded. A nested track() sees only its own misses,
 * which also count towards the enclosing one.
 */
object UnmappedIdTracker {
    private val current = ThreadLocal<MutableSet<UnmappedId>?>()

    fun <T> track(block: () -> T): Pair<T, Set<UnmappedId>> {
        val previous = current.get()
        val misses = linkedSetOf<UnmappedId>()
        current.set(misses)
        try {
            return block() to misses
        } finally {
            previous?.addAll(misses)
            current.set(previous)
        }
    }

    fun record(
        entityType: String,
        serverId: Long,
    ) {
        current.get()?.add(UnmappedId(entityType, serverId))
    }
}
