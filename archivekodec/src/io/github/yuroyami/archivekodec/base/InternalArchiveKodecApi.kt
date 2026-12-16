package io.github.yuroyami.archivekodec.base

/**
 * Marks declarations that are public only so that ArchiveKodec's own modules can share them,
 * such as a decoder's output window or a byte-order helper. They carry no compatibility
 * promise: any release may change or remove them. Code outside ArchiveKodec should not use
 * them; doing so requires `@OptIn(InternalArchiveKodecApi::class)`.
 */
@RequiresOptIn(
    message = "This is ArchiveKodec's internal API, shared between its modules. It may change or be removed in any release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR, AnnotationTarget.TYPEALIAS,
)
public annotation class InternalArchiveKodecApi

/**
 * An exception that reports malformed input under its own type, such as a DEFLATE stream's
 * `InflateException`. When a reader adds the entry and offset to it, the copy is an
 * [ArchiveFormatException].
 */
@InternalArchiveKodecApi
public interface MalformedInputFailure
