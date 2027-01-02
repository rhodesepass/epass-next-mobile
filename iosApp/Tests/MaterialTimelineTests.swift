import XCTest
@testable import EPassNext

final class MaterialTimelineTests: XCTestCase {
    func testTrackPaddingAndSeekCoordinates() {
        let track = MaterialTrack(width: 324, duration: 30)
        XCTAssertEqual(track.x(0), 12)
        XCTAssertEqual(track.x(30), 312)
        XCTAssertEqual(track.seconds(0), 0)
        XCTAssertEqual(track.seconds(324), 30)
        XCTAssertEqual(track.seconds(track.x(13.45)), 13.45, accuracy: 0.001)
        XCTAssertEqual(track.target(at: 7, start: 0, end: 30), .start)
        XCTAssertEqual(track.target(at: 319, start: 0, end: 30), .end)
        XCTAssertEqual(track.target(at: 117, start: 0, end: 30), .seek)
    }

    func testCloseHandlesRemainIndependentlyDraggable() {
        let track = MaterialTrack(width: 324, duration: 100)
        XCTAssertEqual(track.target(at: track.x(10) - 1, start: 10, end: 10.5), .start)
        XCTAssertEqual(track.target(at: track.x(10.5) + 1, start: 10, end: 10.5), .end)
    }

    func testTrimNeverCrossesOppositeHandleOrSourceBoundary() {
        var clip = MaterialClip()
        clip.duration = 12
        clip.start = 3
        clip.end = 8
        MaterialTrack.edit(.start, seconds: 20, clip: &clip)
        XCTAssertEqual(clip.start, 7.5)
        MaterialTrack.edit(.end, seconds: 4, clip: &clip)
        XCTAssertEqual(clip.end, 8)
        MaterialTrack.edit(.start, seconds: -5, clip: &clip)
        MaterialTrack.edit(.end, seconds: 45, clip: &clip)
        XCTAssertEqual(clip.start, 0)
        XCTAssertEqual(clip.end, 12)
        MaterialTrack.edit(.seek, seconds: 6, clip: &clip)
        XCTAssertEqual(clip.length, 12)
    }

    func testPlayheadUsesTenthsFromSelectedStart() {
        XCTAssertEqual(MaterialTimeline.time(10.3 - 10), "00:00.3")
        XCTAssertEqual(MaterialTimeline.time(-0.05), "00:00.0")
        XCTAssertEqual(MaterialTimeline.time(65.999), "01:05.9")
        XCTAssertEqual(MaterialTimeline.time(3600), "60:00.0")
    }
}
