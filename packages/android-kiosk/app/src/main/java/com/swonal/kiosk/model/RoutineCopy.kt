package com.swonal.kiosk.model

/** Copying a routine to a lifter from the Workout Library (the routine's own lifter gets a duplicate). */
object RoutineCopy {
    /** Added to a copy made for the routine's own lifter, so the two can be told apart in their list. */
    const val DUPLICATE_SUFFIX = " (copy)"

    /** The longest routine name a sync server accepts (server-app `SyncTemplateSchema.name`). */
    const val MAX_NAME_LENGTH = 120

    /**
     * The copy's name: the same for another lifter, with [DUPLICATE_SUFFIX] added for the routine's
     * own lifter. Either way it fits [MAX_NAME_LENGTH]: a longer name is shortened (before the
     * suffix), since one routine whose name the server refuses fails the whole sync push.
     */
    fun copyName(name: String, sameLifter: Boolean): String =
        if (sameLifter) shorten(name, MAX_NAME_LENGTH - DUPLICATE_SUFFIX.length) + DUPLICATE_SUFFIX
        else shorten(name, MAX_NAME_LENGTH)

    /** [name] cut to at most [max] chars, never ending on half of a surrogate pair (an emoji, say). */
    private fun shorten(name: String, max: Int): String {
        if (name.length <= max) return name
        val cut = name.take(max)
        return if (cut.last().isHighSurrogate()) cut.dropLast(1) else cut
    }

    /** One lifter a routine can be copied to; [duplicate] = the routine's own lifter. */
    data class Target(val userId: String, val name: String, val duplicate: Boolean)

    /** Every other lifter in [users] order, then the routine's own lifter ([ownerId]) last if listed. */
    fun targets(users: List<User>, ownerId: String): List<Target> {
        val others = users.filter { it.id != ownerId }.map { Target(it.id, it.name, duplicate = false) }
        val owner = users.firstOrNull { it.id == ownerId }?.let { Target(it.id, it.name, duplicate = true) }
        return if (owner != null) others + owner else others
    }
}
