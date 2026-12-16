package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.oneMemberZip
import kotlin.test.Test

class JavaInteropTest {
    @Test fun checksums() = JavaInteropSmoke.checksums()
    @Test fun codecs() = JavaInteropSmoke.codecs()
    @Test fun formatRegistry() = JavaInteropSmoke.formatRegistry()
    @Test fun readers() = JavaInteropSmoke.readers()
    @Test fun buildersAndWriters() = JavaInteropSmoke.buildersAndWriters()

    @Test fun moduleComposition() {
        val data = "composed in Java ".repeat(200).encodeToByteArray()
        JavaInteropSmoke.moduleComposition(oneMemberZip(93, Codecs.ZSTD.compress(data), data), data)
    }
}
