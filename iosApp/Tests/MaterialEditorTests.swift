import XCTest
@testable import EPassNext

final class MaterialEditorTests: XCTestCase {
    private func clip(width: CGFloat = 1920, height: CGFloat = 1080) -> MaterialClip {
        MaterialClip(file: URL(fileURLWithPath: "/clip.mp4"), duration: 5, end: 5,
                     size: CGSize(width: width, height: height))
    }

    func testPreviewAndExportUseTheSameCropForAllOrientations() {
        let output = CGSize(width: 720, height: 1280)
        for var source in [clip(), clip(width: 720, height: 1280), clip(width: 500, height: 1200)] {
            for zoom in [1.0, 2.4, 4.0] {
                source.zoom = zoom
                source.x = 0.84
                source.y = 0.17
                let selection = source.crop
                XCTAssertEqual(selection.width / selection.height, 9.0 / 16.0, accuracy: 0.000001)
                let placement = source.geometry(in: output)
                let scale = placement.width / source.size.width
                XCTAssertEqual(placement.minX + selection.minX * scale, 0, accuracy: 0.000001)
                XCTAssertEqual(placement.minY + selection.minY * scale, 0, accuracy: 0.000001)
                XCTAssertEqual(placement.minX + selection.maxX * scale, output.width, accuracy: 0.000001)
                XCTAssertEqual(placement.minY + selection.maxY * scale, output.height, accuracy: 0.000001)
            }
        }
    }

    func testDragMovesSelectionWithFingerAndPinchAdjustsBox() {
        var source = clip()
        let bounds = CGSize(width: 384, height: 400)
        let initial = source.crop
        source.adjustCrop(translation: CGSize(width: 20, height: 0), scale: 1, viewport: bounds)
        XCTAssertEqual(source.crop.minX, initial.minX + 100, accuracy: 0.001)
        source.adjustCrop(translation: CGSize(width: 1000, height: -1000), scale: 0.1, viewport: bounds)
        XCTAssertEqual(source.crop.width, initial.width / 4)
        XCTAssertEqual(source.crop.maxX, source.size.width, accuracy: 0.001)
        XCTAssertEqual(source.crop.minY, 0)
        source.centerCrop()
        XCTAssertEqual(source.crop, initial)
    }

    func testFirstImportNamesDraftAndOptionalIntroKeepsEdits() {
        var draft = MaterialDraft()
        XCTAssertFalse(draft.canExport)
        draft.select(clip(), name: "湖畔", forIntro: false)
        XCTAssertEqual(draft.title, "湖畔")
        XCTAssertEqual(draft.entrance.type, .fade)
        XCTAssertEqual(draft.entrance.milliseconds, 300)
        XCTAssertTrue(draft.canExport)
        draft.introEnabled = true
        XCTAssertFalse(draft.canExport)
        draft.select(clip(), name: "开场", forIntro: true)
        draft.intro.start = 1.5
        XCTAssertTrue(draft.canExport)
        draft.introEnabled = false
        draft.select(clip(), name: "另一个视频", forIntro: false)
        XCTAssertTrue(draft.canExport)
        XCTAssertEqual(draft.title, "湖畔")
        draft.introEnabled = true
        XCTAssertEqual(draft.intro.start, 1.5)
        draft.title = "  "
        XCTAssertFalse(draft.canExport)
        draft.select(clip(), name: UUID().uuidString, forIntro: false)
        XCTAssertEqual(draft.title, "新素材")
        draft.loop.end = 0.499
        XCTAssertFalse(draft.canExport)
    }
}
