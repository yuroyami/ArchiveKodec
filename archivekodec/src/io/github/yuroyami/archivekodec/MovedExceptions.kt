package io.github.yuroyami.archivekodec

// The exceptions moved to the base package, which every ArchiveKodec module shares. These
// aliases keep Kotlin sources that import them from here compiling. Java and Swift name the
// new package.

/** Moved to [io.github.yuroyami.archivekodec.base.ArchiveException]. */
@Deprecated("Moved to the base package", ReplaceWith("ArchiveException", "io.github.yuroyami.archivekodec.base.ArchiveException"))
public typealias ArchiveException = io.github.yuroyami.archivekodec.base.ArchiveException

/** Moved to [io.github.yuroyami.archivekodec.base.ArchiveFormatException]. */
@Deprecated("Moved to the base package", ReplaceWith("ArchiveFormatException", "io.github.yuroyami.archivekodec.base.ArchiveFormatException"))
public typealias ArchiveFormatException = io.github.yuroyami.archivekodec.base.ArchiveFormatException

/** Moved to [io.github.yuroyami.archivekodec.base.ArchiveSizeException]. */
@Deprecated("Moved to the base package", ReplaceWith("ArchiveSizeException", "io.github.yuroyami.archivekodec.base.ArchiveSizeException"))
public typealias ArchiveSizeException = io.github.yuroyami.archivekodec.base.ArchiveSizeException

/** Moved to [io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException]. */
@Deprecated("Moved to the base package", ReplaceWith("ArchiveUnsupportedException", "io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException"))
public typealias ArchiveUnsupportedException = io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException

/** Moved to [io.github.yuroyami.archivekodec.base.ArchiveIOException]. */
@Deprecated("Moved to the base package", ReplaceWith("ArchiveIOException", "io.github.yuroyami.archivekodec.base.ArchiveIOException"))
public typealias ArchiveIOException = io.github.yuroyami.archivekodec.base.ArchiveIOException

/** Moved to [io.github.yuroyami.archivekodec.base.ArchiveClosedException]. */
@Deprecated("Moved to the base package", ReplaceWith("ArchiveClosedException", "io.github.yuroyami.archivekodec.base.ArchiveClosedException"))
public typealias ArchiveClosedException = io.github.yuroyami.archivekodec.base.ArchiveClosedException

/** Moved to [io.github.yuroyami.archivekodec.base.ArchivePasswordException]. */
@Deprecated("Moved to the base package", ReplaceWith("ArchivePasswordException", "io.github.yuroyami.archivekodec.base.ArchivePasswordException"))
public typealias ArchivePasswordException = io.github.yuroyami.archivekodec.base.ArchivePasswordException

/** Moved to [io.github.yuroyami.archivekodec.base.ArchiveAuthenticationException]. */
@Deprecated("Moved to the base package", ReplaceWith("ArchiveAuthenticationException", "io.github.yuroyami.archivekodec.base.ArchiveAuthenticationException"))
public typealias ArchiveAuthenticationException = io.github.yuroyami.archivekodec.base.ArchiveAuthenticationException
