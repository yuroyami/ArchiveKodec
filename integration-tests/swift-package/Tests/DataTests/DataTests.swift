import Foundation
import XCTest
import ArchiveKodecKit

/// The checks a Swift-only app needs: Data in and out, no KotlinByteArray built by hand,
/// no limits argument, and Kotlin failures caught as Swift errors.
final class DataTests: XCTestCase {
    private let kodec = ArchiveKodec.shared
    private let hello = Data("hello".utf8)
    // A ZIP holding a.txt ("hello", DEFLATE) and the directory dir/.
    private let zip = Data(base64Encoded: "UEsDBBQAAAAIAIMYIliGphA2BwAAAAUAAAAFAAAAYS50eHTLSM3JyQcAUEsDBBQAAAAAAIMYIlgAAAAAAAAAAAAAAAAEAAAAZGlyL1BLAQIUAxQAAAAIAIMYIliGphA2BwAAAAUAAAAFAAAAAAAAAAAAAACAAQAAAABhLnR4dFBLAQIUAxQAAAAAAIMYIlgAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAACAASoAAABkaXIvUEsFBgAAAAACAAIAZQAAAEwAAAAAAA==")!

    func testGzipRoundTrip() throws {
        let packed = try kodec.compress(codec: Codecs.shared.GZIP, data: hello)
        XCTAssertEqual(ArchiveKodec.shared.sniff(bytes: try kodec.bytes(data: packed)), ArchiveFormat.companion.GZIP)
        XCTAssertEqual(try kodec.decompress(codec: Codecs.shared.GZIP, data: packed), hello)
        XCTAssertEqual(try kodec.decompress(data: packed), hello)
    }

    func testZipListsAndReads() throws {
        let reader = try kodec.open(data: zip)
        defer { try? reader.close() }
        let entries = try reader.entries()
        XCTAssertEqual(entries.map { $0.name }, ["a.txt", "dir/"])
        XCTAssertEqual(entries[0].size, 5)
        XCTAssertTrue(entries[1].isDirectory)
        XCTAssertEqual(kodec.data(bytes: try reader.read(entry: entries[0])), hello)
        XCTAssertEqual(try kodec.read(reader: reader, entry: entries[0]), hello)
    }

    func testFailuresThrow() throws {
        XCTAssertThrowsError(try kodec.open(data: Data(count: 64))) { error in
            XCTAssertTrue((error as NSError).kotlinException is ArchiveException)
        }
        let small = try ArchiveLimits.companion.DEFAULT.doCopy { $0.maxUncompressedBytes = 100 }
        let zeros = try kodec.compress(codec: Codecs.shared.ZLIB, data: Data(count: 5000))
        XCTAssertThrowsError(try kodec.decompress(codec: Codecs.shared.ZLIB, data: zeros, limits: small))
    }

    /// The failures of facades.toml's fixtures, with the same kinds as the JVM and JavaScript checks.
    func testFailuresHaveTheirKind() throws {
        func kind(_ call: () throws -> Void) -> ArchiveErrorKind? {
            do {
                try call()
            } catch {
                return ((error as NSError).kotlinException as? ArchiveException)?.kind
            }
            XCTFail("expected a failure")
            return nil
        }
        let small = try ArchiveLimits.companion.DEFAULT.doCopy { $0.maxUncompressedBytes = 100 }
        let zeros = try kodec.compress(codec: Codecs.shared.GZIP, data: Data(count: 5000))
        XCTAssertEqual(kind { _ = try kodec.decompress(codec: Codecs.shared.GZIP, data: zeros, limits: small) }, ArchiveErrorKind.limit)
        XCTAssertEqual(kind { _ = try kodec.decompress(codec: Codecs.shared.GZIP, data: Data([0x1f, 0x8b, 8, 0, 0])) }, ArchiveErrorKind.format)
        XCTAssertEqual(kind { _ = try kodec.open(data: Data(count: 64)) }, ArchiveErrorKind.format)
    }

    func testEmptyData() throws {
        XCTAssertEqual(kodec.data(bytes: try kodec.bytes(data: Data())), Data())
    }
}
