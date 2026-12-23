import AppKit

public enum WindowMode: String, CaseIterable, Sendable {
  case status = "Status"
  case computers = "Computers"
  case logs = "Logs"
  case settings = "Settings"

  public static func visible(computersAvailable: Bool) -> [Self] {
    allCases.filter { $0 != .computers || computersAvailable }
  }

  @MainActor
  public func updateMenuItem(_ item: NSMenuItem, in visibleModes: [Self]) {
    let index = visibleModes.firstIndex(of: self)
    let key = index.map { String($0 + 1) } ?? ""
    let hidden = index == nil
    if item.keyEquivalent != key { item.keyEquivalent = key }
    if item.isHidden != hidden { item.isHidden = hidden }
  }
}
