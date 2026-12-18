package io.github.yuroyami.archivekodec.spi

import kotlin.jvm.JvmStatic

/**
 * Marks ArchiveKodec's service-provider interface: the declarations its modules share with
 * each other, such as a decoder's output window, a codec registrar or a method table. They
 * are public because the modules ship as separate artifacts.
 *
 * The SPI is stable within a major version for modules of the same release, and its binary
 * form is checked like the rest of the API. Modules of different releases are not mixed: the
 * BOM pins them together, and a module's registrar checks [SpiVersion] when it runs. A
 * third-party codec or format may use the SPI, opting in with `@OptIn(ArchiveKodecSpi::class)`,
 * and then builds against one ArchiveKodec version at a time; see docs/extending.md.
 */
@RequiresOptIn(
    message = "This is ArchiveKodec's service-provider interface, shared between its modules. " +
        "It is stable within a major version only for modules of the same release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR, AnnotationTarget.TYPEALIAS,
)
public annotation class ArchiveKodecSpi

/**
 * The version of [ArchiveKodecSpi]. It changes whenever a release changes the SPI in a way a
 * module built against the earlier one cannot run with.
 */
@ArchiveKodecSpi
public object SpiVersion {
    /** The SPI version of this `archivekodec-base`. A module compiled against it keeps the value, since it is a constant. */
    public const val CURRENT: Int = 1

    /**
     * Fail when [module] was compiled against another SPI version than this `archivekodec-base`
     * provides. Call it as `SpiVersion.check("archivekodec-x", SpiVersion.CURRENT)`: the
     * compiler copies [CURRENT] into the calling module, so the two can differ at run time.
     * @throws IllegalStateException naming both versions.
     */
    @JvmStatic
    public fun check(module: String, compiledAgainst: Int) {
        check(compiledAgainst == CURRENT) {
            "$module was built for ArchiveKodec SPI version $compiledAgainst, but archivekodec-base provides version $CURRENT. " +
                "Use the same ArchiveKodec version for every module, for example through the archivekodec-bom platform."
        }
    }

    /** [check], then [value]: for a registrar, `SpiVersion.checked("archivekodec-x", SpiVersion.CURRENT, registry).with(...)`. */
    @JvmStatic
    public fun <T> checked(module: String, compiledAgainst: Int, value: T): T {
        check(module, compiledAgainst)
        return value
    }
}
