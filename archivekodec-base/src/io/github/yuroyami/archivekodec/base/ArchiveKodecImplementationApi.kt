package io.github.yuroyami.archivekodec.base

/**
 * Marks the interfaces that ArchiveKodec grows: [io.github.yuroyami.archivekodec.codec.Codec],
 * its encoders and decoders, and [io.github.yuroyami.archivekodec.archive.ArchiveReader].
 *
 * Calling them is stable API. Implementing them needs `@OptIn(ArchiveKodecImplementationApi::class)`,
 * because a minor release may add members to them, with defaults where it can; an
 * implementation may then need source changes, though code that only calls them never does.
 * This is how new options reach every codec and reader without a major version. Java and
 * Swift do not check Kotlin opt-in markers; the same rule applies there.
 * [io.github.yuroyami.archivekodec.archive.RandomAccessSource] is not marked: implementing it is stable.
 */
@RequiresOptIn(
    message = "A minor release may add members to this interface; implementations may then need source changes. Calling it is stable.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
public annotation class ArchiveKodecImplementationApi
