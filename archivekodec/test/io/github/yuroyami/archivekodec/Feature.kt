package io.github.yuroyami.archivekodec

/** What a test shows about a format feature: that it reads or writes, or that it is refused. */
enum class Support { Accepted, Refused }

/**
 * Marks a test as checking [feature] of [format], one row of
 * `testResources@jvm/compliance/features.tsv`. ComplianceMatrixTest collects the marks into
 * docs/compliance.md; a feature no test marks shows there as untested.
 *
 * Mark a test only for what it asserts: [Support.Accepted] when it checks the right bytes or
 * entries come out, [Support.Refused] when it checks that an [io.github.yuroyami.archivekodec.base.ArchiveException]
 * is thrown for a feature that is not implemented.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@Repeatable
annotation class Feature(val format: String, val feature: String, val support: Support = Support.Accepted)
