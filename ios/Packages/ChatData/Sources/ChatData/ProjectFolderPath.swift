import ChatDomain
import Foundation

/// Remote filesystems can distinguish names that Swift String equality treats as equivalent.
public enum ProjectFolderPath {
  public static func equal(_ lhs: String, _ rhs: String) -> Bool {
    lhs.utf8.elementsEqual(rhs.utf8)
  }

  public static func isAbsolute(_ path: String) -> Bool {
    path.unicodeScalars.first == "/"
  }

  // Browsing is allowed even when the exact path cannot be submitted to the Projects API.
  static func canBind(_ path: String) -> Bool {
    isAbsolute(path) && path.unicodeScalars.count <= 1_024
      && equal(path.trimmingCharacters(in: .ecmaScriptWhitespace), path)
      && !path.utf8.contains(where: { $0 == 0 || $0 == 10 || $0 == 13 })
  }

  public static func abbreviated(_ path: String, home: String) -> String {
    if equal(path, home) { return "~" }
    if home == "/" { return "~" + path }
    guard path.utf8.starts(with: (home + "/").utf8) else { return path }
    return "~" + String(path.unicodeScalars.dropFirst(home.unicodeScalars.count))
  }

  // Some hosts trim the requested name and return a different directory.
  public static func matches(_ path: String, home: String, requested: String?) -> Bool {
    guard let requested else { return true }
    let address = requested.hasPrefix("~") ? abbreviated(path, home: home) : path
    return equal(requested, address) || (address != "/" && equal(requested, address + "/"))
  }

  // A combining mark can join a slash into one Swift Character. Split at the slash scalar.
  public static func name(of path: String, home: String? = nil) -> String? {
    if let home, equal(path, home) { return "~" }
    return path.unicodeScalars.split(separator: "/").last.map(String.init)
  }

  public static func breadcrumbs(_ path: String, home: String) -> [String] {
    var current = path
    var paths = [current]
    while !equal(current, home) && current != "/" {
      let scalars = current.unicodeScalars
      guard let slash = scalars.lastIndex(of: "/") else { break }
      current = slash == scalars.startIndex ? "/" : String(scalars[..<slash])
      paths.append(current)
    }
    return paths.reversed()
  }
}
