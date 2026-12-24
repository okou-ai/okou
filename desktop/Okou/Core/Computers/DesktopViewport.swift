import Foundation

/// All points use AppKit's bottom-left origin until conversion to host pixels.
public struct DesktopViewport: Equatable, Sendable {
  public enum Scale: Equatable, Sendable {
    case fit, actual
    case zoom(CGFloat)
  }

  public private(set) var scale: Scale = .fit
  private var offset = CGSize.zero

  public init() {}

  public struct Layout {
    public let viewport: CGSize
    public let pixels: CGSize
    public let frame: CGRect
    public let factor: CGFloat
    public let actual: CGFloat
    public var cropped: Bool {
      frame.width > viewport.width + 0.5 || frame.height > viewport.height + 0.5
    }

    public var visible: CGRect {
      let clip = frame.intersection(CGRect(origin: .zero, size: viewport))
      return CGRect(
        x: (clip.minX - frame.minX) / frame.width, y: (frame.maxY - clip.maxY) / frame.height,
        width: clip.width / frame.width, height: clip.height / frame.height)
    }

    public func hostPoint(_ point: CGPoint, dragging: Bool) -> (Int, Int)? {
      let x = (point.x - frame.minX) * pixels.width / frame.width
      let y = (frame.maxY - point.y) * pixels.height / frame.height
      guard dragging || (x >= 0 && y >= 0 && x < pixels.width && y < pixels.height) else {
        return nil
      }
      return (Int(min(max(0, x), pixels.width - 1)), Int(min(max(0, y), pixels.height - 1)))
    }
  }

  public func layout(in size: CGSize, pixels: CGSize, backing: CGFloat) -> Layout {
    let fit = min(max(size.width, 1) / pixels.width, max(size.height, 1) / pixels.height)
    let actual = 1 / (fit * max(backing, 1))
    let factor: CGFloat
    switch scale {
    case .fit: factor = 1
    case .actual: factor = actual
    case .zoom(let value): factor = value
    }
    let width = pixels.width * fit * factor
    let height = pixels.height * fit * factor
    func origin(_ distance: CGFloat, _ delta: CGFloat) -> CGFloat {
      distance >= 0 ? distance / 2 : min(0, max(distance, distance / 2 + delta))
    }
    return Layout(
      viewport: size, pixels: pixels,
      frame: CGRect(
        x: origin(size.width - width, offset.width),
        y: origin(size.height - height, offset.height), width: width, height: height),
      factor: factor, actual: actual)
  }

  public mutating func set(_ next: Scale, in layout: Layout, anchor: CGPoint? = nil) {
    let factor: CGFloat
    switch next {
    case .fit:
      self = Self()
      return
    case .actual:
      factor = layout.actual
      scale = .actual
    case .zoom(let zoom):
      guard zoom > 1 else {
        self = Self()
        return
      }
      factor = min(zoom, 5)
      scale = .zoom(factor)
    }
    let point = anchor ?? CGPoint(x: layout.viewport.width / 2, y: layout.viewport.height / 2)
    let ratio = factor / layout.factor
    center(
      x: point.x + (layout.frame.midX - point.x) * ratio,
      y: point.y + (layout.frame.midY - point.y) * ratio,
      in: layout, ratio: ratio)
  }

  public mutating func move(dx: CGFloat, dy: CGFloat, in layout: Layout) {
    center(x: layout.frame.midX + dx, y: layout.frame.midY + dy, in: layout, ratio: 1)
  }

  private mutating func center(x: CGFloat, y: CGFloat, in layout: Layout, ratio: CGFloat) {
    func clamp(_ position: CGFloat, _ length: CGFloat, _ size: CGFloat) -> CGFloat {
      let limit = max(0, (length * ratio - size) / 2)
      return min(limit, max(-limit, position - size / 2))
    }
    offset = CGSize(
      width: clamp(x, layout.frame.width, layout.viewport.width),
      height: clamp(y, layout.frame.height, layout.viewport.height))
  }
}
