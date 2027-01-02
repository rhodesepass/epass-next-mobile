import XCTest

final class NavigationTests: XCTestCase {
    @MainActor private lazy var app = XCUIApplication()

    @MainActor
    private func tap(_ name: String, line: UInt = #line) {
        let button = app.buttons[name].firstMatch
        XCTAssertTrue(button.waitForExistence(timeout: 8), name, line: line)
        XCTAssertTrue(button.isHittable, name, line: line)
        button.tap()
    }

    @MainActor
    func testNewMaterialEntry() throws {
        continueAfterFailure = false
        app.launch()
        defer { XCUIDevice.shared.orientation = .portrait }

        tap("tab-materials")
        tap("新建")
        XCTAssertTrue(app.buttons["选择循环视频"].firstMatch.waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["完成"].firstMatch.isEnabled)
        XCTAssertFalse(app.textFields["素材名称"].exists)
        XCTAssertFalse(app.buttons["叠加"].exists)
        tap("选择循环视频")
        XCTAssertTrue(app.buttons["从相册选择"].firstMatch.waitForExistence(timeout: 3))
        XCTAssertTrue(app.buttons["从文件选择"].firstMatch.exists)
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.14, dy: 0.18)).tap()
        XCUIDevice.shared.orientation = .landscapeLeft
        XCTAssertTrue(app.buttons["选择循环视频"].firstMatch.waitForExistence(timeout: 5))
        XCUIDevice.shared.orientation = .portrait
        tap("返回")
        XCTAssertTrue(app.buttons["新建"].firstMatch.waitForExistence(timeout: 5))
    }

    @MainActor
    func testOfflineNavigation() throws {
        continueAfterFailure = false
        app.launch()
        defer { XCUIDevice.shared.orientation = .portrait }

        tap("tab-photos")
        tap("tab-street")
        tap("打开徽章库")
        tap("新建")
        tap("取消")
        tap("关闭")
        tap("tab-apps")
        XCTAssertTrue(app.staticTexts["应用管理"].firstMatch.waitForExistence(timeout: 4))
        XCTAssertEqual(app.buttons.matching(identifier: "在线").count, 1)
        tap("tab-device")
        tap("tool-cast")
        #if targetEnvironment(simulator)
        XCTAssertTrue(app.staticTexts["选择蓝牙设备"].firstMatch.waitForExistence(timeout: 6))
        tap("关闭")
        XCTAssertTrue(app.buttons["cast-connect"].firstMatch.waitForExistence(timeout: 4))
        XCTAssertFalse(app.switches["兼容编码"].firstMatch.exists)
        XCTAssertFalse(app.buttons["准备整屏投屏"].firstMatch.exists)
        tap("cast-connect")
        XCTAssertTrue(app.staticTexts["选择蓝牙设备"].firstMatch.waitForExistence(timeout: 4))
        tap("关闭")
        #endif
        tap("tab-device")
        tap("tool-logo")
        XCTAssertTrue(app.buttons["选择蓝牙设备"].firstMatch.waitForExistence(timeout: 4))
        XCTAssertFalse(app.secureTextFields["会话令牌"].exists)
        XCTAssertFalse(app.buttons["写入开机 Logo"].exists)
        tap("手动连接局域网")
        XCTAssertTrue(app.secureTextFields["会话令牌"].firstMatch.waitForExistence(timeout: 4))
        XCTAssertFalse(app.buttons["读取开机 Logo 状态"].firstMatch.isEnabled)
        tap("tab-device")
        tap("tool-settings")
        tap("无线网络")
        tap("tab-device")
        XCUIDevice.shared.orientation = .landscapeLeft
        tap("tab-photos")
        tap("tab-device")
        #if targetEnvironment(simulator)
        tap("wireless")
        XCTAssertTrue(app.staticTexts["选择蓝牙设备"].firstMatch.waitForExistence(timeout: 4))
        tap("关闭")
        #endif
    }
}
