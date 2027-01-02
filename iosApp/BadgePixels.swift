import Foundation

/// Two bytes reference a device preset. An edited badge carries its palette and 2-bit pixels.
struct BadgePixels: Equatable {
    private(set) var bytes: Data

    init?(bytes: Data) {
        guard bytes.count == 2 || bytes.count == 264 else { return nil }
        self.bytes = Data(bytes)
    }

    init(preset: UInt16 = 0) {
        bytes = Data([UInt8(truncatingIfNeeded: preset), UInt8(preset >> 8)])
    }

    var preset: Int? {
        guard bytes.count == 2 else { return nil }
        let id = Int(bytes[0]) | Int(bytes[1]) << 8
        return badgePresets.indices.contains(id) ? id : 0
    }

    var expanded: BadgePixels {
        guard let preset else { return self }
        var copy = self
        copy.bytes = badgePresets[preset].image
        return copy
    }

    var cleared: BadgePixels {
        var copy = expanded
        copy.bytes.resetBytes(in: 8..<264)
        return copy
    }

    subscript(color index: Int) -> UInt16 {
        get {
            let data = expanded.bytes
            return UInt16(data[index * 2]) | UInt16(data[index * 2 + 1]) << 8
        }
        set {
            if bytes.count == 2 { self = expanded }
            bytes[index * 2] = UInt8(truncatingIfNeeded: newValue)
            bytes[index * 2 + 1] = UInt8(newValue >> 8)
        }
    }

    subscript(_ cell: Int) -> Int {
        get { Int(expanded.bytes[8 + cell / 4] >> (6 - 2 * (cell % 4))) & 3 }
        set {
            if bytes.count == 2 { self = expanded }
            let shift = 6 - 2 * (cell % 4)
            let offset = 8 + cell / 4
            bytes[offset] = (bytes[offset] & ~(3 << shift)) | (UInt8(newValue) << shift)
        }
    }

    func remap(_ source: (_ x: Int, _ y: Int) -> Int) -> Self {
        var next = expanded
        for i in 0..<1024 { next[i] = self[source(i % 32, i / 32)] }
        return next
    }

    mutating func line(from start: Int, to end: Int, color: Int) {
        var x = start % 32
        var y = start / 32
        let dx = abs(end % 32 - x), dy = -abs(end / 32 - y)
        let sx = x < end % 32 ? 1 : -1, sy = y < end / 32 ? 1 : -1
        var error = dx + dy
        while true {
            let cell = y * 32 + x
            self[cell] = color
            if cell == end { return }
            let twice = error * 2
            if twice >= dy { error += dy; x += sx }
            if twice <= dx { error += dx; y += sy }
        }
    }

    mutating func fill(_ start: Int, color: Int) {
        let source = self[start]
        guard source != color else { return }
        var pending = [start]
        while let cell = pending.popLast() {
            guard self[cell] == source else { continue }
            self[cell] = color
            if cell % 32 > 0 { pending.append(cell - 1) }
            if cell % 32 < 31 { pending.append(cell + 1) }
            if cell >= 32 { pending.append(cell - 32) }
            if cell < 992 { pending.append(cell + 32) }
        }
    }
}

struct BadgeHistory {
    private var frames: [BadgePixels]
    private var position = 0
    init(_ initial: BadgePixels) { frames = [initial] }
    var current: BadgePixels { frames[position] }
    var canUndo: Bool { position > 0 }
    var canRedo: Bool { position + 1 < frames.count }
    mutating func undo() { if canUndo { position -= 1 } }
    mutating func redo() { if canRedo { position += 1 } }
    mutating func commit(_ image: BadgePixels) {
        guard image.expanded != current.expanded else { return }
        frames.removeSubrange((position + 1)...)
        if frames.count == 65 { frames.removeFirst() }
        frames.append(image)
        position = frames.count - 1
    }
}
