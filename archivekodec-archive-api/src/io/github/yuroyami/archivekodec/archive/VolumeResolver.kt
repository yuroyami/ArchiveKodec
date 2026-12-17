package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveException

/**
 * Supplies the other volumes of a multi-volume archive: the parts of a `.7z.001` set, the
 * disks of a split ZIP (`name.z01`, `name.z02`, ... then `name.zip`), and later the volumes of
 * RAR and CAB sets. Pass it as [ArchiveOpenOptions.volumes]; the reader is still opened on
 * one volume, volume 0, and asks for the others by index when it needs them.
 *
 * What an index names is the reader's rule, so that a resolver over file names can follow the
 * archiver's own naming:
 * - byte splits (`name.7z.001`, `name.zip.001`): index `i` is part `i + 1`, so `name.7z.003`
 *   is index 2, and the reader is opened on the first part;
 * - split ZIP (`zip -s`): the reader is opened on `name.zip`, the last disk, and index `i`
 *   from 1 is `name.zNN` with `NN = i` (`name.z01` is index 1), disk `i - 1`.
 *
 * Formats whose volumes name each other, such as CAB's next-cabinet field, ask by name with
 * [volumeNamed]. Like [ExternalMemberResolver], the library never opens files itself: the
 * `archivekodec-io` artifact supplies `SiblingVolumes`, a resolver over the files next to the
 * first one. Treat what the archive asks for as untrusted input.
 *
 * Each call returns a new source that the caller then owns and closes. A reader may ask for the
 * same volume more than once, so return a fresh source each time (an in-memory source whose
 * close does nothing can be returned again). Readers serialize their calls.
 */
public fun interface VolumeResolver {
    /**
     * Volume [index] (0 is the one the reader was opened on), or null when it does not exist.
     * @throws ArchiveException to report a failure, such as a volume that cannot be opened.
     */
    @Throws(ArchiveException::class)
    public fun volume(index: Int): RandomAccessSource?

    /**
     * A name for volume [index] in messages, such as its file name. By default `volume N`.
     */
    public fun name(index: Int): String = "volume $index"

    /**
     * The volume an archive names itself, such as a CAB's next cabinet, or null when it does
     * not exist or this resolver does not look volumes up by name (the default). [name] comes
     * from the archive: refuse names that leave the archive's folder.
     * @throws ArchiveException to report a failure, such as a volume that cannot be opened.
     */
    @Throws(ArchiveException::class)
    public fun volumeNamed(name: String): RandomAccessSource? = null
}
