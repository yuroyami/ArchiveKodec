# Compliance matrix

Each row is a format feature and what the tests show about it: **Accepted** when a test
checks that it reads or writes correctly, **Refused** when a test checks that ArchiveKodec
throws an `ArchiveException` for it, and **Untested** when no test checks it yet.
Generated from the tests' `@Feature` marks by `ComplianceMatrixTest`; do not edit by hand.

| Format | Accepted | Refused | Untested |
| --- | ---: | ---: | ---: |
| [deflate](#deflate) | 7 | 0 | 0 |
| [deflate64](#deflate64) | 2 | 0 | 0 |
| [zlib](#zlib) | 4 | 0 | 0 |
| [gzip](#gzip) | 5 | 0 | 0 |
| [bzip2](#bzip2) | 4 | 0 | 1 |
| [lzma](#lzma) | 2 | 0 | 1 |
| [lzma2](#lzma2) | 2 | 0 | 0 |
| [xz](#xz) | 8 | 0 | 0 |
| [compress](#compress) | 2 | 1 | 0 |
| [lzop](#lzop) | 3 | 0 | 1 |
| [lzo1x](#lzo1x) | 2 | 0 | 0 |
| [lzx](#lzx) | 3 | 0 | 0 |
| [xpress-huffman](#xpress-huffman) | 2 | 0 | 0 |
| [lznt1](#lznt1) | 2 | 0 | 0 |
| [lzip](#lzip) | 2 | 0 | 0 |
| [zstd](#zstd) | 7 | 0 | 0 |
| [brotli](#brotli) | 5 | 0 | 0 |
| [ppmd](#ppmd) | 3 | 0 | 0 |
| [lz4](#lz4) | 8 | 0 | 0 |
| [snappy](#snappy) | 3 | 0 | 0 |
| [lzw](#lzw) | 2 | 0 | 0 |
| [packbits](#packbits) | 1 | 0 | 0 |
| [palmdoc](#palmdoc) | 1 | 0 | 0 |
| [huffcdic](#huffcdic) | 3 | 0 | 1 |
| [lzfse](#lzfse) | 3 | 0 | 0 |
| [zip](#zip) | 20 | 1 | 0 |
| [tar](#tar) | 11 | 0 | 0 |
| [7z](#7z) | 18 | 0 | 0 |
| [ar](#ar) | 7 | 0 | 0 |
| [cpio](#cpio) | 5 | 0 | 0 |
| [iso9660](#iso9660) | 12 | 0 | 1 |
| [udf](#udf) | 7 | 0 | 0 |
| [cab](#cab) | 6 | 0 | 0 |
| [wim](#wim) | 11 | 0 | 0 |
| [squashfs](#squashfs) | 10 | 0 | 0 |
| [xar](#xar) | 6 | 0 | 0 |
| [lha](#lha) | 10 | 1 | 0 |
| [rpm](#rpm) | 6 | 1 | 0 |
| [dmg](#dmg) | 4 | 1 | 0 |
| [hfs](#hfs) | 8 | 2 | 0 |
| [rar](#rar) | 7 | 0 | 0 |
| [sniff](#sniff) | 6 | 0 | 0 |

## deflate

| Feature | Status | Tests |
| --- | --- | --- |
| Decode a raw RFC 1951 stream: stored, fixed and dynamic blocks | Accepted | `CorpusRoundTripTest.canterburyDeflateMatchesTheJdk`, `InflateCursorTest.cursorStopsAfterStoredFixedAndDynamicStreams`, `WrapperDecodeInteropTest.decodesIndependentJdkStreamsAtEveryLevelAndStrategy` |
| Decode with a preset dictionary | Accepted | `EncoderOptionsJvmTest.jdkPresetDictionaryStreamsDecode` |
| Encode at zlib's levels 0 to 9 | Accepted | `EncoderOptionsJvmTest.everySettingDecodesWithTheJdk`, `EncoderOptionsTest.everyLevelStrategyAndWindowRoundTrips` |
| Encode with zlib's strategies (filtered, Huffman only, RLE, fixed) | Accepted | `EncoderOptionsJvmTest.everySettingDecodesWithTheJdk`, `EncoderOptionsTest.everyLevelStrategyAndWindowRoundTrips` |
| Encode with 9 to 15 window bits | Accepted | `EncoderOptionsJvmTest.everySettingDecodesWithTheJdk`, `EncoderOptionsTest.everyLevelStrategyAndWindowRoundTrips` |
| Encode with a preset dictionary | Accepted | `EncoderOptionsJvmTest.presetDictionaryDecodesWithTheJdk`, `EncoderOptionsTest.zlibCarriesAPresetDictionary` |
| Refuse a malformed stream with an ArchiveException | Accepted | `InflateErrorTest.codeLengthCodeMustBeComplete`, `InflateErrorTest.literalLengthCodeCanBeNeitherOverSubscribedNorIncomplete`, `InflateErrorTest.storedBlockLengthMustMatchItsComplement`, and 1 more |

## deflate64

| Feature | Status | Tests |
| --- | --- | --- |
| Decode Deflate64 (64 KiB window, long matches) | Accepted | `Deflate64Test.decodesTheDeflate64Extensions` |
| Encode Deflate64 | Accepted | `Deflate64Test.compressedOutputUsesLongMatchesAndTheWideWindow` |

## zlib

| Feature | Status | Tests |
| --- | --- | --- |
| Decode an RFC 1950 stream with its Adler-32 check | Accepted | `CorpusRoundTripTest.canterburyDeflateMatchesTheJdk`, `GzipGoldenTest.decodesRealZlib`, `WrapperDecodeInteropTest.decodesIndependentJdkStreamsAtEveryLevelAndStrategy` |
| FDICT: decode and encode with a preset dictionary | Accepted | `EncoderOptionsJvmTest.presetDictionaryDecodesWithTheJdk`, `EncoderOptionsTest.zlibCarriesAPresetDictionary` |
| Encode | Accepted | `CorpusRoundTripTest.canterburyDeflateMatchesTheJdk`, `ZlibInteropTest.zlibReadByJdk` |
| Refuse a wrong Adler-32 | Accepted | `WrapperIntegrityTest.rejectsEveryCorruptedTrailerByte` |

## gzip

| Feature | Status | Tests |
| --- | --- | --- |
| Decode an RFC 1952 member | Accepted | `CorpusRoundTripTest.canterburyDeflateMatchesTheJdk`, `GzipGoldenTest.decodesRealGzip`, `WrapperDecodeInteropTest.decodesIndependentJdkStreamsAtEveryLevelAndStrategy` |
| Decode every concatenated member | Accepted | `WrapperDecodeInteropTest.decodesJdkConcatenatedGzipAndRejectsDamagedHeadersAndTrailers`, `WrapperIntegrityTest.concatenatesAllMembersIncludingEmptyMembers` |
| Header fields: name, comment, extra field, header CRC | Accepted | `GzipGoldenTest.decodesForeignGzipOptionalHeaderFields`, `GzipHeaderTest.headerCrcIsTheLow16BitsOfCrc32AndIsCheckedBeforeReturningMetadata`, `GzipHeaderTest.readsTheCpythonFilenameTimeOsAndCompressionHint` |
| Refuse a wrong CRC-32 or size in the trailer | Accepted | `WrapperDecodeInteropTest.decodesJdkConcatenatedGzipAndRejectsDamagedHeadersAndTrailers`, `WrapperIntegrityTest.rejectsEveryCorruptedTrailerByte` |
| Encode | Accepted | `GzipHeaderTest.defaultHeaderAndRegisteredCodecPreserveReproducibleOutput`, `ZlibInteropTest.gzipReadByJdk` |

## bzip2

| Feature | Status | Tests |
| --- | --- | --- |
| Decode at any level | Accepted | `Bzip2Test.aBlockThatEndsAfterFourEqualBytesIsCorrupt`, `Bzip2Test.decodesSystemBzip2Output` |
| Decode concatenated streams | Accepted | `Bzip2Test.concatenatedStreamsDecodeAsOne`, `Bzip2Test.emptyStreamsAllocateNoBlockTable` |
| Decode randomized blocks | Untested |  |
| Refuse a wrong block or stream CRC | Accepted | `Bzip2Test.corruptionIsDetected` |
| Encode at levels 1 to 9 | Accepted | `Bzip2Test.everyLevelWritesItsBlockSize` |

## lzma

| Feature | Status | Tests |
| --- | --- | --- |
| Decode .lzma with a known size | Untested |  |
| Decode .lzma with an end marker | Accepted | `LzmaStreamingTest.bothFormatsDecodeTheSame`, `LzmaXzTest.decodesXzToolOutput` |
| Encode | Accepted | `LzmaXzTest.encodersRoundTrip` |

## lzma2

| Feature | Status | Tests |
| --- | --- | --- |
| Decode raw LZMA2 chunks | Accepted | `LzmaXzTest.decodesXzToolOutput` |
| Encode LZMA chunks, stored when incompressible | Accepted | `LzmaXzTest.encodersRoundTrip` |

## xz

| Feature | Status | Tests |
| --- | --- | --- |
| Decode a stream of LZMA2 blocks | Accepted | `LzmaXzTest.decodesXzToolOutput`, `XzStreamingTest.blocksStreamsPaddingDeltaAndBranchFiltersStream` |
| CRC-32, CRC-64 and SHA-256 checks | Accepted | `LzmaXzTest.corruptionIsDetected`, `LzmaXzTest.decodesXzToolOutput` |
| The delta filter | Accepted | `LzmaXzTest.decodesXzToolOutput`, `XzStreamingTest.blocksStreamsPaddingDeltaAndBranchFiltersStream` |
| Branch filters: x86, PowerPC, IA-64, ARM, ARM-Thumb, SPARC, ARM64 | Accepted | `BranchFilterTest.everyBranchFilterDecodesTheReferenceToolsOutput` |
| The RISC-V branch filter | Accepted | `LzmaXzTest.theArmAndRiscVFiltersDecode`, `XzRiscVTest.readsWhatXzWrote` |
| Check the index against the blocks | Accepted | `LzmaXzTest.corruptionIsDetected` |
| Decode concatenated streams and stream padding | Accepted | `LzmaXzTest.concatenatedStreamsAndPaddingDecode`, `XzStreamingTest.blocksStreamsPaddingDeltaAndBranchFiltersStream` |
| Encode one LZMA2 block with CRC-64 | Accepted | `LzmaXzTest.encodersRoundTrip` |

## compress

| Feature | Status | Tests |
| --- | --- | --- |
| Decode .Z with 10- to 16-bit codes | Accepted | `UnixCompressTest.readsTheReferenceToolsOutput` |
| Decode .Z with 9-bit codes | Refused | `UnixCompressTest.damageWidthNineAndLimitsFail` |
| Encode, block mode | Accepted | `UnixCompressTest.roundTripsThroughEveryWidthAndATableClear` |

## lzop

| Feature | Status | Tests |
| --- | --- | --- |
| Decode LZO1X blocks with Adler-32 and CRC-32 checks | Accepted | `LzopStreamingTest.blocksStoredAndCompressedDecodeTheSame`, `LzopTest.readsTheReferenceToolsOutput` |
| lzop filters and multi-part files | Untested |  |
| Encode | Accepted | `LzopTest.roundTripsAndCompresses` |
| Encode at lzop's levels 1 to 9: LZO1X-1(15), LZO1X-1 and LZO1X-999 | Accepted | `CabWriterInteropTest.lzopReadsEachLevel`, `MsCodecsTest.lzopWritesItsLevelsMethodAndLevel` |

## lzo1x

| Feature | Status | Tests |
| --- | --- | --- |
| Decode a raw LZO1X stream up to its end marker | Accepted | `MsCodecsTest.lzo1xDecodesTheReferenceLibrarysBlock` |
| Encode raw LZO1X at lzop's levels 1 to 9 | Accepted | `MsCodecsTest.lzo1xRoundTripsAtLzopsLevels` |

## lzx

| Feature | Status | Tests |
| --- | --- | --- |
| Decode the cabinet form of LZX, windows of 2^15 to 2^21 bytes | Accepted | `MsCodecsTest.lzxDeclaresItsWindowAgainstTheLimits`, `MsCodecsTest.lzxRefusesRepeatedOffsetsAboveTwoToTheThirtyOne` |
| Encode LZX at wimlib's levels 1 to 100, lazy and near-optimal parsing | Accepted | `MsCodecsTest.lzxRoundTripsAtEachWindow` |
| Encode and decode with x86 E8 call translation | Accepted | `MsCodecsTest.lzxTranslatesE8Calls` |

## xpress-huffman

| Feature | Status | Tests |
| --- | --- | --- |
| Decode MS-XCA LZ77+Huffman streams of 64 KiB blocks | Accepted | `MsCodecsTest.xpressDecodesTheSpecificationExamples` |
| Encode XPRESS Huffman at wimlib's levels 1 to 100 | Accepted | `MsCodecsTest.xpressRoundTripsAtWimlibsLevels` |

## lznt1

| Feature | Status | Tests |
| --- | --- | --- |
| Decode LZNT1 (MS-XCA) chunks, compressed or stored | Accepted | `MsCodecsTest.lznt1DecodesTheSpecificationExample` |
| Encode LZNT1 | Accepted | `MsCodecsTest.lznt1RoundTrips` |

## lzip

| Feature | Status | Tests |
| --- | --- | --- |
| Decode concatenated version 1 members with CRC-32 and size trailers | Accepted | `LzipTest.damageAndLimitsFail`, `LzipTest.readsTheReferenceToolsMembersAndRoundTrips`, `LzmaStreamingTest.referenceStreamsWithSmallDictionariesSlideTheWindow` |
| Encode | Accepted | `LzipTest.readsTheReferenceToolsMembersAndRoundTrips` |

## zstd

| Feature | Status | Tests |
| --- | --- | --- |
| Decode all block, literal and table modes | Accepted | `ZstdStreamingTest.framesSkippableFramesAndChecksumsStream`, `ZstdTest.decodesLibzstdFrames`, `ZstdTest.huffmanWeightsPastTheLastSymbolAreCorrupt` |
| Skippable and concatenated frames | Accepted | `ZstdStreamingTest.framesSkippableFramesAndChecksumsStream`, `ZstdTest.aStreamedWindowLargerThanAnArrayIsUnsupported`, `ZstdTest.skippableAndConcatenatedFrames` |
| The xxHash64 content checksum | Accepted | `ZstdStreamingTest.damageAndLimitsFail`, `ZstdTest.corruptionIsDetected` |
| Decode with a dictionary | Accepted | `ZstdDictionaryTest.readsRawContentFrames`, `ZstdDictionaryTest.readsZstdsDictionaryAndFrames` |
| Encode | Accepted | `ZstdTest.encoderRoundTrips` |
| Encode with a dictionary, as zstd -D does | Accepted | `ZstdDictionaryTest.everyLevelRoundTripsWithADictionary`, `ZstdDictionaryTest.rawContentAndLargeInputsRoundTrip` |
| Train a dictionary, as zstd --train does | Accepted | `ZstdDictionaryTest.trainsTheContentZstdTrains` |

## brotli

| Feature | Status | Tests |
| --- | --- | --- |
| Decode with context modeling and block switching | Accepted | `BrotliTest.decodesReferenceStreams` |
| The static dictionary with all 121 transforms | Accepted | `BrotliTest.decodesReferenceStreams` |
| Encode | Accepted | `BrotliTest.encoderRoundTrips` |
| Decode large-window streams (brotli --large_window) with BrotliCodecs.decoder(largeWindow = true) | Accepted | `BrotliLargeWindowTest.distanceSymbolsPastTheLimitAreRefused`, `BrotliLargeWindowTest.readsLargeWindowStreamsOnlyWhenAskedTo` |
| Encode large-window streams, byte for byte as brotli --large_window | Accepted | `BrotliLargeWindowTest.writesWhatTheBrotliToolWrites` |

## ppmd

| Feature | Status | Tests |
| --- | --- | --- |
| Decode PPMd var.I rev. 1 with restart and cut-off restore | Accepted | `PpmdTest.readsZipArchivesWithBothRestoreMethods` |
| The freeze restore method | Accepted | `PpmdFreezeTest.encodesAsSevenZipsFreezeBuildAndDecodesBack`, `PpmdFreezeTest.everyOrderRoundTripsWhenFrozen` |
| Encode | Accepted | `PpmdTest.encoderRoundTrips` |

## lz4

| Feature | Status | Tests |
| --- | --- | --- |
| Decode LZ4 frames, concatenated | Accepted | `Lz4HistoryTest.genuineLinkedFrameRestoresThroughBothPublicEntryPoints`, `Lz4SequenceTest.referenceConcatenationRestoresEveryFrameThroughBothEntryPoints`, `Lz4Test.decodesCliFrame` |
| Decode legacy frames | Accepted | `Lz4SequenceTest.legacyFramesDecodeAtAnyBoundary` |
| Skip all 16 skippable-frame types | Accepted | `Lz4SequenceTest.allSkippableMagicsWorkBeforeBetweenAndAfterFrames`, `Lz4SequenceTest.skippableOnlySequencesAndZeroLengthPayloadsProduceNoOutput` |
| Descriptor, block and content checksums | Accepted | `Lz4ChecksumTest.contentChecksumCoversCompleteDecodedOutputIncludingEmptyFrames`, `Lz4ChecksumTest.descriptorAndOptionalFieldsAreProtectedByHeaderChecksum`, `Lz4ChecksumTest.everyBlockChecksumCoversStoredBytesIncludingEmptyBlocks` |
| Decode a raw block | Accepted | `Lz4ConformanceTest.completeReferenceBlockHonorsItsSlice` |
| Decode frames and blocks that need a dictionary (lz4 -D, frame dictionary IDs) | Accepted | `Lz4DictionaryTest.readsFramesThatNameADictionaryAndFramesThatDoNot` |
| Encode frames: block sizes, checksums, content size, linked blocks | Accepted | `EncoderOptionsTest.lz4FramesFollowTheirOptions`, `Lz4CompressionSliceTest.frameBlocksReadTheirOwnSliceIncludingTheShortTail`, `Lz4Test.frameRoundTrip` |
| Encode frames and blocks with a dictionary (lz4 -D), with or without a dictionary ID | Accepted | `Lz4DictionaryTest.blocksRoundTripWithADictionary`, `Lz4DictionaryTest.everyLevelAndBlockModeRoundTripsWithADictionary` |

## snappy

| Feature | Status | Tests |
| --- | --- | --- |
| Decode and encode a raw block | Accepted | `SnappyCompressionTest.copyOffsetsSelectTheShortestWireFormAndStopAt65535`, `SnappyTest.decodesForeignCopyAndOverlapVectors`, `SnappyTest.decodesLibsnappyStreamWithHighOffsetBits` |
| Decode and encode framed .sz with CRC-32C checks | Accepted | `SnappyFramingTest.aLongCompressedChunkDecodesOnBothPaths`, `SnappyFramingTest.decodesIndependentStoredCompressedAndMultipleChunks`, `SnappyFramingTest.encoderHandlesChunkBoundariesAndUsesStoredFallback`, and 1 more |
| Concatenated streams, repeated identifiers and skippable chunks | Accepted | `SnappyFramingTest.acceptsConcatenationRepeatIdentifiersAndUninterpretedSkippableChunks` |

## lzw

| Feature | Status | Tests |
| --- | --- | --- |
| Decode PDF, TIFF and GIF LZW: bit orders, early change, literal widths | Accepted | `LzwTest.gifSpecificationSampleDecodesAndEncodesExactly`, `LzwTest.pdfSpecificationExampleDecodesAndEncodesExactly` |
| Encode in every form it decodes | Accepted | `LzwTest.everyFormRoundTripsAcrossTableFillsAndClears`, `LzwTest.gifSpecificationSampleDecodesAndEncodesExactly`, `LzwTest.pdfSpecificationExampleDecodesAndEncodesExactly` |

## packbits

| Feature | Status | Tests |
| --- | --- | --- |
| Decode and encode PackBits | Accepted | `PackBitsTest.runsAndLiteralsRoundTripAtEveryBoundary`, `PackBitsTest.tiffSpecificationExampleDecodesAndEncodesExactly` |

## palmdoc

| Feature | Status | Tests |
| --- | --- | --- |
| Decode and encode PalmDOC | Accepted | `PalmDocTest.everyKindOfByteDecodesAndEncodesExactly`, `PalmDocTest.recordsRoundTripAndTextCompresses` |

## huffcdic

| Feature | Status | Tests |
| --- | --- | --- |
| Decode HUFF/CDIC MOBI text | Accepted | `HuffCdicTest.codesOfThreeNineAndTwelveBitsAcrossTwoCdicRecords`, `HuffCdicTest.eightBitCodesPickPhrasesAndAPhraseMadeOfPhrases` |
| Encode a book's text records with one shared phrase dictionary (HUFF and CDIC records) | Accepted | `HuffCdicTest.aBookOfTextCompressesBetterThanPalmDoc`, `HuffCdicTest.encodedRecordsReadBackIncludingTheEdgeCases`, `HuffCdicTest.randomRecordsAndOptionsReadBack`, and 2 more |
| Store dictionary phrases as HUFF/CDIC data of shorter phrases | Accepted | `HuffCdicTest.phrasesAreStoredAsCodesWhenThatIsSmaller` |
| Calibre's MOBI reader decodes the encoded records | Untested |  |

## lzfse

| Feature | Status | Tests |
| --- | --- | --- |
| Decode LZFSE streams: raw, LZVN and LZFSE blocks, concatenated streams, whole or streamed | Accepted | `LzfseInteropTest.whatTheToolWritesDecodesAndTheEncoderWritesTheSame`, `LzfseTest.aStreamedDecodeWritesWhatAWholeOneReturns`, `LzfseTest.rawLzvnAndLzfseBlocksDecode` |
| Decode raw LZVN streams | Accepted | `LzfseTest.rawLzvnDecodes` |
| Encode LZFSE streams byte for byte as lzfse -encode, and raw LZVN streams | Accepted | `LzfseInteropTest.whatTheToolWritesDecodesAndTheEncoderWritesTheSame`, `LzfseTest.sessionsWriteWhatTheArrayCallWrites`, `LzfseTest.theEncoderWritesWhatTheToolWrote`, and 1 more |

## zip

| Feature | Status | Tests |
| --- | --- | --- |
| Read STORE and DEFLATE members | Accepted | `ZipInteropTest.jdkZipReadByUs`, `ZipReaderTest.listsAndExtractsRealZip` |
| Read Deflate64, bzip2, LZMA, zstd, xz and PPMd members | Accepted | `ZipStreamedMethodsTest.membersStreamWithTheSameBytesAndFailures` |
| Read Shrink, Reduce and Implode members | Accepted | `ZipLegacyFixturesTest.membersMatchWhatUnzipAndSevenZipExtract`, `ZipLegacyFixturesTest.rawPkzipReduceAndImplodeStreams`, `ZipLegacyMethodsTest.implodeWithEitherWindowAndEitherTreeCount`, and 2 more |
| ZIP64 sizes, offsets and counts | Accepted | `ArchiveFacadeTest.opensForeignContainersThroughBothOverloads`, `ZipEndMetadataInteropTest.conditionalZip64EntryPayloadsAgreeWithJdk`, `ZipInteropTest.zip64LongCommentsAgreeWithJdkCentralDirectoryReader` |
| A launcher or self-extracting prefix before the archive | Accepted | `ZipPrefixTest.classicLaunchersOpenThroughBothFacadeOverloadsAndDirectReader`, `ZipPrefixTest.zip64LaunchersResolveEndAndLocalHeaderOffsets` |
| Members whose sizes follow their data (flag bit 3) | Accepted | `ZipCodecRegistryInteropTest.jdkInflaterReplacementReadsForeignZipIncludingDataDescriptors`, `ZipReadingOptionsTest.descriptorEntriesReadWithAndWithoutTheSignature` |
| Refuse a local header that contradicts the central directory | Accepted | `ZipHeaderConsistencyTest.readRejectsALocalMethodContradiction`, `ZipHeaderConsistencyTest.readRejectsALocalNameContradiction`, `ZipReaderTest.aLocalExtraFieldPaddedByZipalignStillLists` |
| Refuse overlapping members | Accepted | `ZipOverlapInteropTest.jdkDecodesBothOverlappingMembersWithValidChecksumsButReaderRejectsTheirStructure`, `ZipOverlapTest.originalReportedStoreFixtureIsRejected`, `ZipOverlapTest.storedPayloadContainingAnotherCompleteMemberIsRejected` |
| UTF-8 names (flag bit 11) and the Unicode path extra field | Accepted | `ZipNameEncodingTest.independentJavaUtf8NamesIncludeSupplementaryCharacters`, `ZipUnicodePathTest.independentJavaUnicodePathFixturePreservesStoredFallbackBytes` |
| CP437 names | Accepted | `ZipNameEncodingTest.independentJavaCp437NamesAndAllHighBytesDecodeExactly`, `ZipNameEncodingTest.unflaggedUtf8LookingBytesAreCp437WithoutGuessing` |
| ZipCrypto and WinZip AES members | Accepted | `EncryptionTest.winZipAesReadsWithThePasswordAndEitherProvider`, `EncryptionTest.zipCryptoIsReadAndMarkedInsecure`, `ZipHeaderConsistencyTest.realZipCryptoArchiveIsListedAsEncryptedWithoutDecodingCiphertext` |
| PKWARE strong encryption | Refused | `ZipHeaderConsistencyTest.encryptedFlagsAreReportedAndRejectedBeforeCodecInvocation`, `ZipHeaderConsistencyTest.maskedHeaderEncryptionIsUnsupportedRatherThanANameMismatch` |
| Split archives (.z01 ... .zip) and byte splits (.zip.001, ...) through a volume resolver | Accepted | `MultiVolumeInteropTest.byteSplitZipMatches7z`, `MultiVolumeInteropTest.splitZipMatches7zAndUnzip`, `MultiVolumeTest.aLastPartThatStartsWithZerosIsNotAnEmptyTar`, and 5 more |
| Write STORE and DEFLATE members | Accepted | `ZipInteropTest.ourZipReadByJdk`, `ZipStreamInteropTest.theJdkReadsADeflatedStreamedArchive` |
| Write entry by entry to a ByteSink, with data descriptors | Accepted | `ZipStreamTest.entriesRoundTripThroughZipReader`, `ZipStreamTest.filesWithDataUseADataDescriptor` |
| Write ZIP64 when sizes or counts need it | Accepted | `ZipInteropTest.zip64EntryCountRoundTrip`, `ZipStreamInteropTest.anEntryPastFourGibibytesUsesZip64AndReadsBack` |
| Write Deflate64, bzip2, LZMA, zstd, xz and PPMd members through a codec registry | Accepted | `ZipWriterMethodsTest.aMissingModuleIsNamed`, `ZipWriterMethodsTest.everyMethodRoundTripsInBothWriters`, `ZipWriterMethodsTest.lzmaHasZipsHeaderAndTheEndMarkerFlag`, and 2 more |
| Read zstd members under the deprecated method 20 | Accepted | `ZipWriterMethodsTest.theDeprecatedZstdNumberReads` |
| Write EntrySpecs: files, directories and symbolic links, strict about dropped metadata | Accepted | `ZipWriterMethodsTest.entrySpecsKeepWhatZipHolds` |
| Append entries in place: new members after the last one and a new central directory, the others untouched | Accepted | `ZipEditorInteropTest.referenceToolsReadEditedArchives`, `ZipEditorTest.aFailedAppendLeavesTheArchiveAsItWas`, `ZipEditorTest.anArchiveCommentInTheOptionsReplacesTheOldOne`, and 3 more |
| Delete entries in place: the central directory rewritten, data left or compacted | Accepted | `ZipEditorInteropTest.referenceToolsReadEditedArchives`, `ZipEditorTest.compactionGivesTheBytesOfWritingTheRestAtOnce`, `ZipEditorTest.compactionKeepsDescriptorsAndEncryptedMembers`, and 2 more |

## tar

| Feature | Status | Tests |
| --- | --- | --- |
| Read v7 and ustar, with the pathname prefix | Accepted | `ArchiveFacadeTest.opensForeignContainersThroughBothOverloads`, `TarChecksumTest.validV7HeadersNeedNoUstarMagic`, `TarNameLayoutTest.independentUstarLongPathAndOldGnuTimeRecordsKeepTheirNames` |
| GNU long names and long link names | Accepted | `ArchiveFacadeTest.opensForeignContainersThroughBothOverloads`, `TarNameLayoutTest.gnuLongNamesOverrideEveryFollowingHeaderLayout` |
| pax x and g records | Accepted | `TarPaxSparseTest.globalRecordsApplyToEveryLaterMember`, `TarPaxSparseTest.paxPathAndMtimeOverrideTheUstarHeader` |
| Sparse members: GNU S, pax 0.0, 0.1 and 1.0 | Accepted | `TarPaxSparseTest.forwardAndPushReadersExpandSparseMembersToo`, `TarPaxSparseTest.sparseMembersExpandWithZeroFilledHoles` |
| Check every header checksum, unsigned and signed | Accepted | `TarChecksumTest.independentUnsignedAndLegacySignedHeadersRemainReadable`, `TarChecksumTest.invalidChecksumFieldsCannotHideBehindAValidPrefix` |
| Read and write as a stream | Accepted | `TarStreamTest.forwardReadsAgreeWithTheSeekableReader`, `TarStreamTest.theStreamWriterWritesWhatTarWriterWrites` |
| Write ustar with GNU long names | Accepted | `TarWriterTest.unsplittableNamesUsePaxPathRecords`, `TarWriterTest.ustarHeaderContainsOctalMetadataMagicVersionAndUnsignedChecksum` |
| Write pax records: long names and links, large sizes and ids, nanosecond times, owner names, extended attributes | Accepted | `EntrySpecWriterTest.paxRoundTripsThroughTheReader`, `EntrySpecWriterTest.strictRefusesWhatTarDrops` |
| Write symbolic and hard links | Accepted | `EntrySpecWriterTest.paxRoundTripsThroughTheReader` |
| Write character and block devices and FIFOs | Accepted | `EntrySpecWriterTest.paxRoundTripsThroughTheReader` |
| Write sparse files as pax GNU sparse 1.0 | Accepted | `EntrySpecWriterTest.aSparseFileStoresOnlyItsData`, `EntrySpecWriterTest.paxRoundTripsThroughTheReader` |

## 7z

| Feature | Status | Tests |
| --- | --- | --- |
| Copy, LZMA, LZMA2, PPMd, Deflate, Deflate64 and bzip2 folders | Accepted | `SevenZipTest.everySupportedCoderReads` |
| Delta and the branch filters | Accepted | `SevenZipTest.bcjFilteredLargeMembersMatchTheirChecksums` |
| The BCJ2 filter | Accepted | `SevenZipBcj2InteropTest.readsWhat7ZipWritesWithBcj2`, `SevenZipTest.bcj2SizesAreCheckedBeforeTheOutputIsAllocated` |
| 7-Zip-zstd's zstd coder (04F71101) | Accepted | `SevenZipTest.sevenZipZstdFoldersDecode` |
| Compressed headers | Accepted | `SevenZipTest.solidFolderListsBothFilesAndDecodesOnce`, `SevenZipTest.treeMetadata` |
| Solid folders, decoded once | Accepted | `SevenZipTest.bcjFilteredLargeMembersMatchTheirChecksums`, `SevenZipTest.solidFolderListsBothFilesAndDecodesOnce` |
| AES-256 encrypted folders and headers | Accepted | `EncryptionTest.sevenZipAesReadsDataAndEncryptedHeaders` |
| Multi-volume archives (.7z.001, .7z.002, ...) joined through a volume resolver | Accepted | `MultiVolumeInteropTest.sevenZipVolumesMatch7z`, `MultiVolumeTest.sevenZipFirstVolumeAloneAsksForAResolver`, `MultiVolumeTest.sevenZipMissingVolumeIsNamed`, and 2 more |
| Write folders of Copy, LZMA and LZMA2 with a CRC per file, from memory, to a RandomAccessSink or entry by entry | Accepted | `SevenZipWriterInteropTest.sevenZipTestsAndExtractsEveryOption`, `SevenZipWriterTest.arraySinkAndStreamWriterGiveTheSameBytes`, `SevenZipWriterTest.dataMustMatchItsSize`, and 5 more |
| Write solid folders split by file count and size, or one folder per file | Accepted | `SevenZipWriterInteropTest.sevenZipTestsAndExtractsEveryOption`, `SevenZipWriterTest.randomEntriesRoundTrip`, `SevenZipWriterTest.solidBlocksSplitByCountAndSize` |
| Write LZMA-compressed headers, or plain ones | Accepted | `SevenZipWriterInteropTest.sevenZipTestsAndExtractsEveryOption`, `SevenZipWriterTest.everyCoderReadsBack` |
| Write EntrySpecs: empty files and directories, symbolic links, times and attributes, strict about dropped metadata | Accepted | `SevenZipWriterInteropTest.sevenZipTestsAndExtractsEveryOption`, `SevenZipWriterTest.emptyArchivesAndEmptyEntries`, `SevenZipWriterTest.entriesKeepTheirMetadata`, and 1 more |
| Write PPMd, bzip2, Deflate and Deflate64 folders through a codec registry | Accepted | `SevenZipWriterInteropTest.sevenZipTestsAndExtractsEveryOption`, `SevenZipWriterTest.everyCoderReadsBack`, `SevenZipWriterTest.largeInputsCrossTheCodersBuffers` |
| Write Delta and the branch filters, up to three before the compressor | Accepted | `SevenZipWriterInteropTest.sevenZipTestsAndExtractsEveryOption`, `SevenZipWriterTest.everyCoderReadsBack` |
| Write BCJ2 folders as 7-Zip lays them out | Accepted | `SevenZipWriterInteropTest.sevenZipListsTheCodersAsItWritesThem`, `SevenZipWriterInteropTest.sevenZipTestsAndExtractsEveryOption`, `SevenZipWriterTest.everyCoderReadsBack` |
| Write 7-Zip-zstd's zstd coder (04F71101) | Accepted | `SevenZipWriterInteropTest.bsdtarExtractsZstdFolders` |
| Write AES-256 encrypted folders | Accepted | `SevenZipWriterInteropTest.sevenZipListsTheCodersAsItWritesThem`, `SevenZipWriterInteropTest.sevenZipTestsAndExtractsEveryOption`, `SevenZipWriterTest.encryptedArchivesNeedThePassword`, and 1 more |
| Write AES-256 encrypted headers | Accepted | `SevenZipWriterInteropTest.sevenZipTestsAndExtractsEveryOption`, `SevenZipWriterTest.encryptedArchivesNeedThePassword` |

## ar

| Feature | Status | Tests |
| --- | --- | --- |
| GNU long names through // | Accepted | `ArLongNameTest.realGnuArchiveKeepsItsNamesOffsetsAndObjectBytes`, `ArSymbolIndexTest.realLlvmGnu64ArchiveListsOnlyTheObjectAndReadsItsExactBytes` |
| BSD #1/n names and the symbol index | Accepted | `ArBsdTest.realAppleArchiveSkipsTheSortedIndexAndReadsExactObjects`, `ArBsdTest.realLlvm64ArchiveSkipsTheWideIndexAndReadsExactObjects`, `ArBsdTest.realLlvmArchiveSkipsTheUnsortedIndexAndReadsExactObjects` |
| COFF long names | Accepted | `ArLongNameTest.realCoffLibraryReturnsSeparateNamesAndExactObjectBytes` |
| GNU thin archives through an ExternalMemberResolver | Accepted | `ArThinTest.listsWithoutTheMemberFiles`, `ArThinTest.readsThroughTheResolver` |
| Write GNU and BSD ar | Accepted | `ArWriterTest.duplicateNamesKeepOrderAndReuseOnlyTheNameTable`, `ArWriterTest.longUnicodeAndSpaceNamesRoundTripWithoutNormalization`, `ArWriterTest.shortMembersUseFixedHeadersAndNewlinePadding`, and 1 more |
| Write GNU and BSD symbol indexes from given symbols | Accepted | `EntrySpecWriterTest.gnuAndBsdSymbolIndexes` |
| Write GNU thin archives | Accepted | `EntrySpecWriterTest.thinArchivesNameTheirMembers` |

## cpio

| Feature | Status | Tests |
| --- | --- | --- |
| Read newc, crc, odc and old binary | Accepted | `ArCpioTest.readsCpioNewc`, `ArCpioTest.readsCpioOdc`, `CpioIntegrityTest.oldBinaryCpioReadsInBothByteOrders` |
| Hard links share the last nonempty body | Accepted | `CpioIntegrityTest.lastNonemptyPayloadWinsAndEmptyAliasesDoNotEraseIt`, `CpioIntegrityTest.readsBsdcpioNewcHardLinks`, `CpioIntegrityTest.readsBsdcpioOdcHardLinks` |
| Check the crc format's byte sum | Accepted | `CpioIntegrityTest.rejectsBadCarrierChecksumForEveryAliasWithPhysicalContext`, `CpioWriterJvmTest.crcByteSumWrapsAtThirtyTwoBits`, `CpioWriterTest.crcChecksumsCoverUnsignedDataAndDetectCorruption` |
| Write newc, crc and odc | Accepted | `CpioWriterTest.everyNameAndBodyRemainderUsesZeroPaddingAtFourByteBoundaries`, `CpioWriterTest.headersKeepAllThirteenFieldsInOrderWithoutSignedTruncation`, `CpioWriterTest.odcRoundTripsAndRefusesValuesItsFieldsCannotHold` |
| Write EntrySpecs: links, devices and FIFOs with inodes and link counts | Accepted | `EntrySpecWriterTest.cpioTakesEntrySpecs` |

## iso9660

| Feature | Status | Tests |
| --- | --- | --- |
| Read ISO 9660 names and files | Accepted | `IsoReaderTest.jolietAndPlainNames` |
| Joliet names | Accepted | `IsoReaderTest.jolietAndPlainNames` |
| Rock Ridge names, modes, times and symbolic links | Accepted | `IsoReaderTest.rockRidgeNamesModesTimesLinksAndRelocatedDirectories` |
| Files recorded in several extents | Untested |  |
| Interleaved files | Accepted | `IsoReaderTest.interleavedFilesAreReadFromTheirFileUnits` |
| zisofs version 1 files (RRIP ZF), decompressed | Accepted | `IsoUdfZisofsInteropTest.xorrisoZisofsMatchesItsOwnExtraction`, `IsoUdfZisofsTest.corruptZisofsFailsWithArchiveExceptions`, `IsoUdfZisofsTest.zisofsVersion1IsDecompressed` |
| zisofs version 2 files (ZF version 2 or Z2, zlib), decompressed | Accepted | `IsoUdfZisofsInteropTest.xorrisoZisofsMatchesItsOwnExtraction`, `IsoUdfZisofsTest.zisofsVersion2IsDecompressed` |
| Write ISO 9660 images at levels 1 to 3, names mapped, unique and sorted | Accepted | `IsoWriterTest.invalidEntriesAreRefused`, `IsoWriterTest.plainNamesFollowEachLevel`, `IsoWriterTest.strictWritingRefusesWhatTheImageDrops`, and 1 more |
| Write Rock Ridge: names, modes, ids, times, symbolic and hard links, devices, FIFOs and sockets | Accepted | `IsoWriterInteropTest.xorrisoBsdtarAndSevenZipExtractWhatTheReaderReads`, `IsoWriterTest.rockRidgeRoundTripsThroughTheReader` |
| Write Joliet UTF-16 names | Accepted | `IsoWriterInteropTest.xorrisoBsdtarAndSevenZipExtractWhatTheReaderReads`, `IsoWriterTest.jolietKeepsUnicodeNamesWithoutRockRidge` |
| Write files of 4 GiB or more in several extents | Accepted | `IsoWriterInteropTest.aFileOfFourAndAHalfGibibytesTakesTwoExtents` |
| Write an El Torito no-emulation boot entry, with an optional boot information table | Accepted | `IsoWriterInteropTest.xorrisoBsdtarAndSevenZipExtractWhatTheReaderReads`, `IsoWriterTest.aCatalogListsEachBootEntryWithItsPlatform`, `IsoWriterTest.elToritoBootsTheImageNamed` |
| Write zisofs version 1 files | Accepted | `IsoWriterInteropTest.xorrisoBsdtarAndSevenZipExtractWhatTheReaderReads`, `IsoWriterTest.rockRidgeRoundTripsThroughTheReader`, `IsoWriterTest.zisofsForEveryFileButTheBootImage` |

## udf

| Feature | Status | Tests |
| --- | --- | --- |
| UDF 1.02 to 2.60 file entries and extended file entries, names, modes, owners and times | Accepted | `IsoUdfZisofsInteropTest.genisoimageUdfBridgeImagesMatch7z`, `IsoUdfZisofsTest.corruptUdfFailsWithArchiveExceptions`, `IsoUdfZisofsTest.udfAllocationDescriptorsSparseExtentsLinksAndTimes`, and 1 more |
| Short, long and extended allocation descriptors, continuations, embedded data and unrecorded extents | Accepted | `IsoUdfZisofsTest.udfAllocationDescriptorsSparseExtentsLinksAndTimes` |
| UDF symbolic links (path components) read as their target | Accepted | `IsoUdfZisofsTest.udfAllocationDescriptorsSparseExtentsLinksAndTimes` |
| The UDF 2.50 and 2.60 metadata partition, with its mirror | Accepted | `IsoUdfZisofsTest.udfMetadataPartition` |
| The virtual allocation table of write-once media, UDF 1.50 and 2.00 layouts | Accepted | `IsoUdfZisofsTest.udfVirtualAllocationTable` |
| Sparable partitions remapped through their sparing table | Accepted | `IsoUdfZisofsTest.udfSparablePartition` |
| Bridge images list the UDF tree unless they carry Rock Ridge | Accepted | `IsoUdfZisofsInteropTest.genisoimageUdfBridgeImagesMatch7z`, `IsoUdfZisofsTest.bridgeImagesListTheirUdfTreeUnlessAskedForIso9660` |

## cab

| Feature | Status | Tests |
| --- | --- | --- |
| Stored and MSZIP folders | Accepted | `CabReaderTest.foldersReservesHistoryAndNames`, `CabReaderTest.gcabStoredAndMszipFolders` |
| LZX folders | Accepted | `CabReaderTest.lzxFolder`, `CabReaderTest.lzxFolderLongerThanItsWindowSlides` |
| Quantum folders, windows of 2^10 to 2^21 bytes | Accepted | `CabQuantumInteropTest.aLargeQuantumFolderStreams`, `CabQuantumInteropTest.everyWindowSizeMatchesCabextract`, `CabReaderTest.quantumEveryWindowSize`, and 1 more |
| Files that span cabinets, read through a VolumeResolver | Accepted | `CabSetInteropTest.aLargeFolderStreamsAcrossCabinets`, `CabSetInteropTest.setsMatchCabextract`, `CabSetTest.aBlockSplitThroughSeveralCabinets`, and 1 more |
| Write stored, MSZIP and LZX folders, files across folders | Accepted | `CabWriterInteropTest.cabextractAndGcabExtractEachMethod`, `CabWriterTest.eachMethodReadsBack`, `CabWriterTest.filesGoAcrossFolders`, and 2 more |
| Write cabinet sets split at a size, folders continued across cabinets | Accepted | `CabWriterInteropTest.cabextractFollowsEachSet`, `CabWriterTest.aFolderWhoseFileListDoesNotFitIsRefused`, `CabWriterTest.setsSplitAtTheCabinetSize` |

## wim

| Feature | Status | Tests |
| --- | --- | --- |
| Uncompressed, XPRESS and LZX resources | Accepted | `WimReaderTest.readsEachCompression` |
| Deduplicated resources with SHA-1 checks | Accepted | `WimReaderTest.identicalFilesShareOneResource`, `WimReaderTest.refusalsDamageAndLimits` |
| Several images as 1/, 2/ | Accepted | `WimLzmsTest.readsSolidResources`, `WimReaderTest.imagesAreNumberedDirectories` |
| LZMS resources | Accepted | `WimLzmsTest.readsLzmsChunks` |
| Solid resources (.esd), LZMS, LZX or XPRESS | Accepted | `WimLzmsTest.readsSolidResources` |
| Alternate data streams as file:stream entries | Accepted | `WimLzmsTest.listsAlternateDataStreams` |
| Split WIMs (.swm parts) read through a VolumeResolver from the first part | Accepted | `WimSplitInteropTest.splitWimsMatchWimlib`, `WimSplitTest.readsASplitWimFromItsFirstPart` |
| Symbolic links and junctions listed as links with their targets | Accepted | `WimLinksInteropTest.linksMatchWimlibApply` |
| Write uncompressed, XPRESS and LZX WIMs, data stored once per SHA-1 | Accepted | `WimWriterInteropTest.wimlibVerifiesAndAppliesEachCompression`, `WimWriterTest.duplicatesAreStoredOnce`, `WimWriterTest.eachCompressionReadsBack` |
| Write several images with their names and descriptions | Accepted | `WimWriterInteropTest.wimlibAppliesEachImage`, `WimWriterTest.imagesAreListedByIndex` |
| Write alternate data streams and hard links | Accepted | `WimWriterInteropTest.wimlibListsStreamsAndLinks`, `WimWriterTest.streamsAndHardLinks` |

## squashfs

| Feature | Status | Tests |
| --- | --- | --- |
| gzip, LZMA, LZO, xz, LZ4 and zstd | Accepted | `SquashfsReaderTest.everyCompressorReadsTheSameFiles` |
| Fragments and sparse blocks | Accepted | `SquashfsReaderTest.aHandMadeImageReads`, `SquashfsReaderTest.everyCompressorReadsTheSameFiles` |
| Symbolic links, devices and FIFOs | Accepted | `SquashfsReaderTest.everyCompressorReadsTheSameFiles`, `SquashfsReaderTest.fullTreeTypesAndBlocks` |
| Extended attributes in the user., trusted. and security. namespaces | Accepted | `SquashfsWriterTest.everyCompressorRoundTripsThroughTheReader` |
| Write gzip, LZMA, LZO, xz, LZ4 and zstd with mksquashfs's compressor options | Accepted | `SquashfsWriterInteropTest.unsquashfsExtractsWhatEveryCompressorWrites`, `SquashfsWriterInteropTest.unsquashfsStatNamesTheCompressorOptions`, `SquashfsWriterTest.compressorOptionsAreWrittenAsMksquashfsWritesThem`, and 1 more |
| Write fragments, holes and duplicate files stored once | Accepted | `SquashfsWriterInteropTest.unsquashfsExtractsWhatEveryCompressorWrites`, `SquashfsWriterTest.everyCompressorRoundTripsThroughTheReader` |
| Write symbolic and hard links, devices, FIFOs, sockets and owners | Accepted | `SquashfsWriterInteropTest.unsquashfsExtractsWhatEveryCompressorWrites`, `SquashfsWriterTest.everyCompressorRoundTripsThroughTheReader` |
| Write extended attributes through the xattr table | Accepted | `SquashfsWriterInteropTest.unsquashfsRestoresTheExtendedAttributes`, `SquashfsWriterTest.everyCompressorRoundTripsThroughTheReader` |
| Write directory indexes for directories across metadata blocks | Accepted | `SquashfsWriterInteropTest.unsquashfsExtractsWhatEveryCompressorWrites`, `SquashfsWriterTest.aDirectoryAcrossMetadataBlocksGetsAnIndex` |
| The same entries give the same image, listed as mksquashfs -reproducible's | Accepted | `SquashfsWriterInteropTest.theListingMatchesMksquashfs`, `SquashfsWriterTest.theSameEntriesGiveTheSameBytes` |

## xar

| Feature | Status | Tests |
| --- | --- | --- |
| The zlib table of contents and its SHA-1, SHA-256 or MD5 checksum | Accepted | `XarReaderTest.everyEncodingReadsTheSameTree`, `XarReaderTest.sha256ChecksumsAndExtendedAttributes` |
| Stored, gzip (zlib), bzip2, xz, LZMA and LZFSE members | Accepted | `XarInteropTest.everyCompressionAndChecksumReadsAsBsdtarExtracts`, `XarReaderTest.everyEncodingReadsTheSameTree` |
| Archived and extracted SHA-1, SHA-256 and MD5 checksums | Accepted | `XarInteropTest.everyCompressionAndChecksumReadsAsBsdtarExtracts`, `XarReaderTest.everyEncodingReadsTheSameTree`, `XarReaderTest.sha256ChecksumsAndExtendedAttributes` |
| Directories, symbolic links and hard links | Accepted | `XarInteropTest.everyCompressionAndChecksumReadsAsBsdtarExtracts`, `XarReaderTest.everyEncodingReadsTheSameTree` |
| Extended attributes | Accepted | `XarReaderTest.sha256ChecksumsAndExtendedAttributes` |
| Write stored, zlib, bzip2, xz and LZFSE members with SHA-1, SHA-256 or MD5 checksums, links, devices, owners, times and extended attributes | Accepted | `XarWriterInteropTest.bsdtarListsAndExtractsWhatTheWriterWrites`, `XarWriterInteropTest.sevenZipTestsAndExtractsWhatTheWriterWrites`, `XarWriterTest.anEntryChoosesItsEncoding`, and 2 more |

## lha

| Feature | Status | Tests |
| --- | --- | --- |
| Header levels 0 to 3, extended headers, CRC-16 checks | Accepted | `LhaFixturesTest.everyArchiveReadsAsLhasaExtractsIt`, `LhaReaderTest.levelThreeHeadersDirectoriesAndLinks`, `LhaReaderTest.lh5AndLh7MembersDecode`, and 1 more |
| -lh4- to -lh7- members | Accepted | `LhaFixturesTest.everyArchiveReadsAsLhasaExtractsIt`, `LhaReaderTest.lh5AndLh7MembersDecode` |
| -lh1- members (adaptive Huffman) | Accepted | `LhaFixturesTest.everyArchiveReadsAsLhasaExtractsIt`, `LhaReaderTest.lh1MembersDecode` |
| LArc's -lzs-, -lz4- and -lz5- members | Accepted | `LhaFixturesTest.everyArchiveReadsAsLhasaExtractsIt`, `LhaReaderTest.lz5MembersDecodeFromTheInitialRingBuffer` |
| -lhx- (UNLHA32) and -lk7- (LHARK) members | Accepted | `LhaFixturesTest.everyArchiveReadsAsLhasaExtractsIt` |
| Directories and symbolic links | Accepted | `LhaFixturesTest.everyArchiveReadsAsLhasaExtractsIt`, `LhaReaderTest.levelThreeHeadersDirectoriesAndLinks` |
| -lh2- members (adaptive Huffman, 8 KiB window) | Accepted | `LhaReaderTest.lh2MembersDecode` |
| -lh3- members | Refused | `LhaReaderTest.lh3MembersAreRefused` |
| PMarc's -pm1- and -pm2- members | Accepted | `LhaFixturesTest.everyArchiveReadsAsLhasaExtractsIt`, `LhaReaderTest.pmarcMembers` |
| Self-extracting archives, read from the first header past the stub | Accepted | `LhaReaderTest.selfExtractingArchivesAreReadPastTheirStub` |
| Write -lh5-, -lh6-, -lh7- and stored members at header levels 0 to 2, with directories, symbolic links, modes, owners and times | Accepted | `LhaWriterInteropTest.bsdtarListsAndExtractsWhatTheWriterWrites`, `LhaWriterInteropTest.lhasaTestsAndExtractsWhatTheWriterWrites`, `LhaWriterTest.anEntryChoosesItsMethod`, and 3 more |

## rpm

| Feature | Status | Tests |
| --- | --- | --- |
| Lead, signature and main headers; the file list from the header, header SHA-256 or SHA-1 checked | Accepted | `RpmInteropTest.everyPayloadReadsAsRpm2cpioExtracts`, `RpmReaderTest.everyCompressorReadsTheSamePackage`, `RpmReaderTest.strippedCpioAndOldFileNames` |
| gzip, bzip2, xz, LZMA, zstd and stored cpio payloads | Accepted | `RpmInteropTest.everyPayloadReadsAsRpm2cpioExtracts`, `RpmReaderTest.everyCompressorReadsTheSamePackage` |
| rpm 4.12's stripped cpio (07070X) for files of 4 GiB or more | Accepted | `RpmReaderTest.strippedCpioAndOldFileNames` |
| MD5, SHA-1 and SHA-256 file digests | Accepted | `RpmInteropTest.everyPayloadReadsAsRpm2cpioExtracts`, `RpmReaderTest.digestsAreChecked`, `RpmReaderTest.everyCompressorReadsTheSamePackage` |
| Directories, symbolic links, hard links, devices; ghost files left out | Accepted | `RpmInteropTest.everyPayloadReadsAsRpm2cpioExtracts`, `RpmReaderTest.everyCompressorReadsTheSamePackage`, `RpmReaderTest.strippedCpioAndOldFileNames` |
| Payload compressors and formats other than these (drpm) | Refused | `RpmReaderTest.unknownCompressorsAndPayloadFormatsAreRefused` |
| Write binary packages: package fields and dependencies, the file list with SHA-256 digests, header and payload digests, gzip, bzip2, xz, zstd or stored cpio payloads | Accepted | `RpmWriterInteropTest.rpmChecksListsAndExtractsWhatTheWriterWrites`, `RpmWriterTest.anEmptyPackageReadsBack`, `RpmWriterTest.eachCompressionReadsBack`, and 1 more |

## dmg

| Feature | Status | Tests |
| --- | --- | --- |
| Zero, raw, ADC, zlib, bzip2, LZFSE and LZMA (xz) chunks | Accepted | `DmgInteropTest.imagesConvertAsDmg2imgAndExtractAs7z`, `DmgInteropTest.lzfseChunksReadAsTheVolume`, `DmgReaderTest.everyChunkTypeReadsTheSameVolume`, and 1 more |
| Partitions listed as raw images, with their CRC-32 | Accepted | `DmgInteropTest.imagesConvertAsDmg2imgAndExtractAs7z`, `DmgReaderTest.apfsPartitionsAreOnlyListedAsImages`, `DmgReaderTest.imagesWithoutHfsListTheirPartitions` |
| The files of an HFS+ or HFSX partition | Accepted | `DmgInteropTest.imagesConvertAsDmg2imgAndExtractAs7z`, `DmgReaderTest.everyChunkTypeReadsTheSameVolume` |
| Images without an XML property list | Refused | `DmgReaderTest.imagesWithoutAPropertyListAreRefused` |
| Write disk images: an HFS+ volume in a GUID partition table or alone, or raw bytes; zlib, bzip2, LZFSE or uncompressed chunks with CRC-32s | Accepted | `DmgWriterInteropTest.dmg2imgConvertsAndTheDiskChecks`, `DmgWriterInteropTest.sevenZipExtractsTheFiles`, `DmgWriterTest.eachCompressionAndLayoutReadsBack`, and 3 more |

## hfs

| Feature | Status | Tests |
| --- | --- | --- |
| The catalog B-tree: folders, files, Unix modes, owners and dates | Accepted | `DmgInteropTest.mkfsVolumesListNoFiles`, `DmgInteropTest.volumesPassFsckAndReadAs7zExtracts`, `DmgReaderTest.hfsVolumesReadEveryFile`, and 1 more |
| Forks of more than eight extents (extents overflow file) | Accepted | `DmgInteropTest.volumesPassFsckAndReadAs7zExtracts`, `DmgReaderTest.hfsVolumesReadEveryFile` |
| Hard links (iNode files), symbolic links | Accepted | `DmgReaderTest.hfsVolumesReadEveryFile` |
| Resource forks as file:rsrc entries | Accepted | `DmgInteropTest.volumesPassFsckAndReadAs7zExtracts`, `DmgReaderTest.hfsVolumesReadEveryFile` |
| Extended attributes stored inline | Accepted | `DmgReaderTest.hfsVolumesReadEveryFile` |
| decmpfs-compressed files: zlib, LZVN and LZFSE, inline or in the resource fork | Accepted | `DmgInteropTest.volumesPassFsckAndReadAs7zExtracts`, `DmgReaderTest.hfsVolumesReadEveryFile` |
| HFSX volumes, HFS+ in an HFS wrapper, any block size | Accepted | `DmgInteropTest.volumesPassFsckAndReadAs7zExtracts`, `DmgReaderTest.hfsVolumesReadEveryFile` |
| Other decmpfs compression types | Refused | `DmgReaderTest.unknownDecmpfsTypesAndPlainHfsAreRefused` |
| HFS (Mac OS Standard) volumes | Refused | `DmgReaderTest.unknownDecmpfsTypesAndPlainHfsAreRefused` |
| Write HFS+ and HFSX volumes: folders, files, resource forks, hard and symbolic links, devices, owners, dates and inline extended attributes, names decomposed and ordered as macOS orders them | Accepted | `HfsWriterInteropTest.fsckAcceptsTheVolumes`, `HfsWriterInteropTest.namesAreInApplesOrder`, `HfsWriterInteropTest.sevenZipExtractsTheFiles`, and 3 more |

## rar

| Feature | Status | Tests |
| --- | --- | --- |
| RAR4 stored members | Accepted | `RarReaderTest.rar4StoredMembersLinksAndDirectories` |
| RAR 2.9 compression: LZ77, PPMd and filters with the virtual machine | Accepted | `Rar29Test.aMemberLargerThanTheHeapStreams`, `Rar29Test.everyMemberStreamsWhatAWholeReadReturns`, `Rar29Test.lzssPpmdFiltersAndUnicodeNamesDecodeWithTheirCrc`, and 2 more |
| RAR5 compression, delta, x86 and ARM filters | Accepted | `RarFixturesTest.aDamagedBlake2spHashIsCaught`, `RarFixturesTest.everyMemberReadsAsTheReferenceToolsExtractIt`, `RarReaderTest.rar5PasswordsAndVolumes`, and 2 more |
| Solid archives | Accepted | `Rar20AudioTest.aSolidMemberContinuesTheAudioState`, `RarReaderTest.aFailedSolidReadDoesNotSkipAMember`, `RarReaderTest.rar5SolidStreamsAndFilters`, and 1 more |
| RAR 1.5 and 2.0 compression | Accepted | `Rar20AudioInteropTest.unarAndSevenZipExtractTheWritersAudioBlocks`, `Rar20AudioTest.aSolidMemberContinuesTheAudioState`, `Rar20AudioTest.audioBlocksSwitchWithLzBlocks`, and 3 more |
| Encrypted members and headers | Accepted | `RarFixturesTest.aDamagedBlake2spHashIsCaught`, `RarFixturesTest.everyMemberReadsAsTheReferenceToolsExtractIt`, `RarFixturesTest.passwordsAreAskedForAndChecked`, and 3 more |
| Multi-volume members | Accepted | `RarFixturesTest.everyMemberReadsAsTheReferenceToolsExtractIt`, `RarFixturesTest.theSameFilesInEveryVersion`, `RarFixturesTest.volumesThatCannotBeFollowed`, and 1 more |

## sniff

| Feature | Status | Tests |
| --- | --- | --- |
| Name every signed format from its header | Accepted | `CabReaderTest.sniffsAndOpens`, `DmgReaderTest.sniffsAndOpens`, `LhaReaderTest.sniffsAndOpens`, and 5 more |
| ISO 9660's signature at byte 32769 | Accepted | `IsoReaderTest.sniffsAtByte32769` |
| Never name brotli, raw LZMA or raw Snappy | Accepted | `MagicTest.streamsWithoutASignatureAreNeverNamed` |
| UDF's BEA01 volume recognition sequence at byte 32769 | Accepted | `IsoUdfZisofsTest.udfOnlyImagesAreListedFromTheirFileEntries` |
| HFS+'s signature at byte 1024 | Accepted | `DmgReaderTest.sniffsAndOpens` |
| A DMG's koly trailer in its last 512 bytes | Accepted | `DmgReaderTest.sniffsAndOpens` |
