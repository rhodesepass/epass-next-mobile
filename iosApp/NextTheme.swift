import EPassShared
import SwiftUI

private extension Color {
    init(argb: Int64) {
        self.init(.sRGB, red: Double((argb >> 16) & 255) / 255,
                  green: Double((argb >> 8) & 255) / 255, blue: Double(argb & 255) / 255)
    }
}

struct NextTheme {
    let dark: Bool
    private let palette: NextPalette

    init(dark: Bool) {
        self.dark = dark
        palette = dark ? NextDesign.shared.sableOps : NextDesign.shared.loneTrail
    }

    var page: Color { Color(argb: palette.page) }
    var panel: Color { Color(argb: palette.panel) }
    var inset: Color { Color(argb: palette.inset) }
    var ink: Color { Color(argb: palette.ink) }
    var muted: Color { Color(argb: palette.muted) }
    var rule: Color { Color(argb: palette.rule) }
    var action: Color { Color(argb: palette.action) }
    var actionText: Color { Color(argb: palette.actionText) }
    var accent: Color { Color(argb: palette.actionInk) }
    var highlight: Color { Color(argb: palette.actionTint) }
    var data: Color { Color(argb: palette.data) }
    var danger: Color { Color(argb: palette.danger) }

    func heading(_ size: CGFloat = 16) -> Font {
        .custom(dark ? "ChakraPetch-Bold" : "Jost-Regular", size: size, relativeTo: .headline).bold()
    }

    func body(_ size: CGFloat = 15) -> Font {
        .custom(dark ? "Barlow-Regular" : "Jost-Regular", size: size, relativeTo: .body)
    }

    var number: Font {
        .custom(dark ? "IBMPlexMono-Regular" : "SpaceMono-Regular", size: 14, relativeTo: .body)
    }
}

extension EnvironmentValues {
    var nextTheme: NextTheme { NextTheme(dark: colorScheme == .dark) }
}

struct SectionHeading: View {
    @Environment(\.nextTheme) private var theme
    let title: String

    init(_ title: String) { self.title = title }

    var body: some View {
        HStack(spacing: 8) {
            theme.action.frame(width: 4, height: 18)
            Text(title).font(theme.heading()).accessibilityAddTraits(.isHeader)
        }
        .frame(minHeight: 22)
    }
}

struct ActionStyle: ButtonStyle {
    @Environment(\.nextTheme) private var theme
    @Environment(\.isEnabled) private var enabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(theme.body(15).weight(.semibold))
            .padding(8)
            .frame(maxWidth: .infinity, minHeight: 48)
            .foregroundStyle(enabled ? theme.actionText : theme.muted)
            .background(enabled ? theme.action : theme.inset)
            .opacity(configuration.isPressed ? 0.72 : 1)
            .contentShape(Rectangle())
    }
}

struct Panel<Content: View>: View {
    @Environment(\.nextTheme) private var theme
    @ViewBuilder let content: Content

    var body: some View {
        VStack(alignment: .leading, spacing: 12) { content }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(theme.panel)
            .overlay(Rectangle().strokeBorder(theme.rule, lineWidth: 1))
    }
}
