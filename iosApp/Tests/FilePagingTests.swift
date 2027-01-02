import XCTest
@testable import EPassNext

final class FilePagingTests: XCTestCase {
    private func stat(_ path: String) throws -> DeviceEntry {
        try DeviceEntry(path, stat: Data(count: 20))
    }

    @MainActor func testPrefetchUsesBufferedNamesBeforeFetchingAnotherPage() async throws {
        let initial = FileDirectory(path: "/root", generation: 1)
        XCTAssertNil(initial.nextPage)
        let names = (0..<30).map { "file\($0)" }
        let first = try await initial.readingMore(page: { folder, cursor, previous in
            XCTAssertEqual(folder, "/root")
            XCTAssertEqual(cursor, 0)
            XCTAssertNil(previous)
            return (names, 103)
        }, stat: stat)
        XCTAssertEqual(first.entries.map(\.name), Array(names.prefix(24)))
        XCTAssertFalse(first.nearEnd(first.entries[18]))
        XCTAssertTrue(first.nearEnd(first.entries[19]))
        XCTAssertNotNil(first.nextPage)

        let second = try await first.readingMore(page: { _, _, _ in
            XCTFail("Buffered names should be consumed first")
            return ([], nil)
        }, stat: stat)
        XCTAssertEqual(second.entries.map(\.name), names)
        XCTAssertNotEqual(first.nextPage, second.nextPage)
        let end = try await second.readingMore(page: { _, cursor, previous in
            XCTAssertEqual(cursor, 103)
            XCTAssertEqual(previous, names.last)
            return ([], nil)
        }, stat: stat)
        XCTAssertNil(end.nextPage)
        XCTAssertEqual(end.entries, second.entries)
    }

    @MainActor func testNewListingInvalidatesQueuedPrefetchEvenOnSamePath() async throws {
        func read(_ path: String, _ generation: Int) async throws -> FileDirectory {
            try await FileDirectory(path: path, generation: generation)
                .readingMore(page: { _, _, _ in (["item"], 1) }, stat: stat)
        }
        let first = try await read("/root", 1)
        let token = try XCTUnwrap(first.nextPage)
        let refreshed = try await read("/root", 1)
        let child = try await read("/root/child", 1)
        let reconnected = try await read("/root", 2)
        for listing in [refreshed, child, reconnected] {
            XCTAssertNotEqual(token, listing.nextPage)
        }
    }

    @MainActor func testFailedMetadataCanRetryWithoutSkippingRows() async throws {
        let first = try await FileDirectory(path: "/", generation: 1)
            .readingMore(page: { _, _, _ in (["one"], 29) }, stat: stat)
        do {
            _ = try await first.readingMore(page: { _, _, _ in (["two", "three"], nil) }) { path in
                if path == "/three" { throw PassIssue("disconnected") }
                return try self.stat(path)
            }
            XCTFail("Expected a metadata failure")
        } catch is PassIssue {}
        XCTAssertEqual(first.entries.map(\.name), ["one"])
        let retried = try await first.readingMore(page: { _, cursor, previous in
            XCTAssertEqual(cursor, 29)
            XCTAssertEqual(previous, "one")
            return (["two", "three"], nil)
        }, stat: stat)
        XCTAssertEqual(retried.entries.map(\.name), ["one", "two", "three"])
        XCTAssertNil(retried.nextPage)
    }

    @MainActor func testNavigationCancellationStopsAfterInFlightStat() async throws {
        let first = try await FileDirectory(path: "/root", generation: 1)
            .readingMore(page: { _, _, _ in (["one"], 1) }, stat: stat)
        let pending = Task { @MainActor in
            try await first.readingMore(page: { _, _, _ in (["two", "three"], nil) }) { path in
                XCTAssertEqual(path, "/root/two")
                withUnsafeCurrentTask { $0?.cancel() }
                return try self.stat(path)
            }
        }
        do {
            _ = try await pending.value
            XCTFail("Cancelled directory read finished")
        } catch is CancellationError {}
        XCTAssertEqual(first.entries.map(\.name), ["one"])
    }
}
