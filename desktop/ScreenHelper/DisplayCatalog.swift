import Foundation

struct DisplaySource: Equatable {
  let id: UInt32
  let bounds: CGRect
  let pixelWidth: Int
  let rotation: Double

  func size(flags: Int) -> (Int, Int) {
    let limit = CGFloat([flags & 4 != 0 ? 2160 : 1080, 1080, 1440, 2160][(flags >> 3) & 3])
    let scale = min(
      CGFloat(pixelWidth) / bounds.width, (limit * 16 / 9) / bounds.width,
      limit / bounds.height)
    return (max(2, Int(bounds.width * scale) & ~1), max(2, Int(bounds.height * scale) & ~1))
  }

}

// Only the helper sees Core Graphics IDs. Retire a wire ID on unplug, even
// if the OS subsequently recycles the corresponding display number.
struct DisplayCatalog {
  private(set) var sources: [UInt32: DisplaySource] = [:]
  private var nextID: UInt32 = 1
  private var primary: UInt32 = 0
  private(set) var active: UInt32 = 0
  private(set) var epoch: UInt32 = 0
  private var selection: UInt32 = 0
  var current: DisplaySource? { sources[active] }

  mutating func update(
    _ displays: [DisplaySource], primary: UInt32, requested: UInt32? = nil, restarting: Bool = false
  ) -> Bool {
    let old = current
    var next: [UInt32: DisplaySource] = [:]
    for display in displays {
      if let id = sources.first(where: { $0.value.id == display.id })?.key {
        next[id] = display
      } else {
        next[nextID] = display
        nextID += 1
      }
    }
    let reset = restarting || requested != nil || epoch == 0
    guard next != sources || self.primary != primary || reset else {
      return false
    }
    self.primary = primary
    sources = next
    if epoch == 0 {
      active = next.first { $0.value.id == primary }?.key ?? 0
    } else if let requested {
      selection += 1
      if next[requested] != nil { active = requested }
    }
    if current == nil { active = 0 }
    if reset || old != current { epoch += 1 }
    return true
  }

  mutating func restart() {
    epoch += 1
  }

  mutating func handoff() {
    selection = 0
    active = sources.first { $0.value.id == primary }?.key ?? 0
    // Ignore failure callbacks from the previous viewer's capture.
    restart()
  }

  func packet(flags: Int) -> Data {
    var data = Data()
    func append<T: FixedWidthInteger>(_ value: T) {
      var bytes = value.bigEndian
      withUnsafeBytes(of: &bytes) { data.append(contentsOf: $0) }
    }
    let (width, height) = current?.size(flags: flags) ?? (0, 0)
    append(epoch)
    append(selection)
    append(active)
    append(UInt16(width))
    append(UInt16(height))
    for (id, display) in sources.sorted(by: { $0.key < $1.key }) {
      append(id)
      append(UInt16(display.bounds.width))
      append(UInt16(display.bounds.height))
      data.append(display.id == primary ? 1 : 0)
    }
    return data
  }
}
