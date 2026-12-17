import Darwin
import Foundation

/// Where a Desktop bundle runs from, and how a copy from a read-only volume moves into a
/// writable Applications folder.
public enum DesktopInstallLocation {
  public enum Plan: Equatable, Sendable {
    /// Copy the running bundle into Applications, replacing an older or unreadable copy.
    case install
    /// Applications already contains this version or a newer one; open that copy instead.
    case openInstalled(version: String)
  }

  /// Sparkle cannot replace a bundle on a read-only volume, such as its mounted disk image.
  public static func isOnReadOnlyVolume(_ url: URL) -> Bool {
    (try? url.resourceValues(forKeys: [.volumeIsReadOnlyKey]).volumeIsReadOnly) == true
  }

  public static func plan(runningVersion: String, installedVersion: String?) -> Plan {
    guard let installedVersion, let installed = DesktopVersion(installedVersion),
      let running = DesktopVersion(runningVersion), installed >= running
    else { return .install }
    return .openInstalled(version: installedVersion)
  }

  /// Copies `source` to `destination`, where `retireExisting` first removes any bundle already
  /// there. The bundle is copied to a temporary folder on the destination volume and moved into
  /// place only once complete, so a failed copy neither replaces a working bundle nor leaves a
  /// partial one at `destination`. The copy keeps its code signature. Its quarantine attribute is
  /// removed so Gatekeeper does not translocate the relaunched copy back to a read-only location;
  /// this is the same signed bundle that the user has already opened.
  public static func install(
    _ source: URL, at destination: URL,
    retireExisting: (URL) throws -> Void = {
      try FileManager.default.trashItem(at: $0, resultingItemURL: nil)
    }
  ) throws {
    let files = FileManager.default
    let staging = try files.url(
      for: .itemReplacementDirectory, in: .userDomainMask,
      appropriateFor: destination.deletingLastPathComponent(), create: true)
    defer { try? files.removeItem(at: staging) }
    let copy = staging.appendingPathComponent(destination.lastPathComponent)
    try files.copyItem(at: source, to: copy)
    try removeQuarantine(from: copy)
    if files.fileExists(atPath: destination.path) { try retireExisting(destination) }
    try files.moveItem(at: copy, to: destination)
  }

  static func removeQuarantine(from bundle: URL) throws {
    var paths = [bundle.path]
    if let entries = FileManager.default.enumerator(at: bundle, includingPropertiesForKeys: nil) {
      for case let entry as URL in entries { paths.append(entry.path) }
    }
    for path in paths where removexattr(path, "com.apple.quarantine", XATTR_NOFOLLOW) != 0 {
      let code = errno
      guard code == ENOATTR else {
        let reason = String(cString: strerror(code))
        throw DesktopFailure(
          "quarantine_removal_failed",
          "Unable to clear the copied app's quarantine attribute (\(reason), errno \(code)).")
      }
    }
  }
}
