import Foundation
import XCTest
@testable import EPassNext

final class PackageJobTests: XCTestCase {
    private let priorKey = "epass.pendingPackageJob"
    private let first = PackageJob(id: String(repeating: "a", count: 32), owner: "001122334455",
                                   system: false, removing: false, storage: "sd")
    private let second = PackageJob(id: String(repeating: "b", count: 32), owner: "112233445566",
                                    system: true, removing: true, storage: "nand")

    @MainActor private func temporaryStore(_ test: (PackageJobStore, URL, UserDefaults) throws -> Void) throws {
        let suite = "PackageJobTests." + UUID().uuidString
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(suite)
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer {
            defaults.removePersistentDomain(forName: suite)
            try? FileManager.default.removeItem(at: directory)
        }
        try test(PackageJobStore(base: directory, defaults: defaults), directory, defaults)
    }

    @MainActor func testMigrateLegacyOnlyOnOriginalDeviceAndRecoverAfterRelaunch() async throws {
        try temporaryStore { store, directory, defaults in
            let bytes = try JSONEncoder().encode(first)
            defaults.set(bytes, forKey: priorKey)
            XCTAssertNil(try store.load(second.owner))
            try store.begin(second)
            XCTAssertEqual(defaults.data(forKey: priorKey), bytes)
            XCTAssertEqual(try store.load(first.owner), first)
            XCTAssertNil(defaults.data(forKey: priorKey))
            // Simulate interruption between publishing the file and deleting the old preference.
            defaults.set(bytes, forKey: priorKey)
            let reopened = PackageJobStore(base: directory, defaults: defaults)
            XCTAssertEqual(try reopened.load(first.owner), first)
            XCTAssertNil(defaults.data(forKey: priorKey))
            XCTAssertEqual(try reopened.load(second.owner), second)
            try reopened.finish(first)
            XCTAssertNil(try reopened.load(first.owner))
            XCTAssertEqual(try reopened.load(second.owner), second)
        }
    }

    @MainActor func testStaleReceiptsAndInvalidMigrationCannotReplaceCurrentJob() async throws {
        try temporaryStore { store, directory, defaults in
            try store.begin(first)
            let other = PackageJob(id: second.id, owner: first.owner, system: true, removing: false, storage: "nand")
            XCTAssertThrowsError(try store.begin(other))
            XCTAssertThrowsError(try store.finish(other))
            XCTAssertThrowsError(try store.load("../outside"))
            let bytes = try JSONEncoder().encode(other)
            defaults.set(bytes, forKey: priorKey)
            XCTAssertThrowsError(try store.load(first.owner))
            XCTAssertEqual(defaults.data(forKey: priorKey), bytes)
            XCTAssertNil(try store.load(second.owner))
            defaults.removeObject(forKey: priorKey)
            XCTAssertEqual(try store.load(first.owner), first)
            try Data("damaged".utf8).write(to: directory.appendingPathComponent("PackageJobs/001122334455.json"))
            XCTAssertThrowsError(try store.begin(other))
            try store.begin(second)
            XCTAssertEqual(try store.load(second.owner), second)
        }
    }

    func testPollRequiresMatchingJobAndAction() throws {
        let request = ["action": "install", "job": first.id, "scope": "app", "storage": "sd"]
        XCTAssertEqual(try first.result(["job": first.id, "pending": true]), .waiting)
        XCTAssertEqual(try first.result(["job": first.id, "pending": false, "request": request]), .completed)
        XCTAssertEqual(try first.result(["job": first.id, "error": 114, "pending": false, "request": request]), .rejected)
        XCTAssertEqual(try first.result(["job": first.id, "error": 19]), .rejected)
        for (key, value) in ["action": "remove", "job": second.id, "scope": "system", "storage": "nand"] {
            var mismatch = request
            mismatch[key] = value
            XCTAssertThrowsError(try first.result(["job": first.id, "pending": false, "request": mismatch]))
        }
        XCTAssertThrowsError(try first.result(["job": first.id, "pending": false]))
        XCTAssertThrowsError(try first.result(["job": first.id, "pending": 0, "request": request]))
        XCTAssertThrowsError(try first.result(["pending": false, "error": 116]))
        XCTAssertThrowsError(try first.result(["job": first.id, "error": 999]))
    }

    @MainActor func testMissingTaskKeepsLocalRecordUntilAcknowledged() async throws {
        try temporaryStore { store, _, _ in
            try store.begin(first)
            XCTAssertEqual(try first.result(["job": first.id, "error": 2, "pending": false]), .missing)
            XCTAssertEqual(try first.result(["error": 2]), .missing)
            XCTAssertThrowsError(try first.result(["job": second.id, "error": 2]))
            XCTAssertThrowsError(try first.result(["job": first.id, "pending": true, "error": 2]))
            XCTAssertEqual(try store.load(first.owner), first)
            try store.finish(first)
            XCTAssertNil(try store.load(first.owner))
        }
    }
}
