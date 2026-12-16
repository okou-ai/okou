import Darwin
import Foundation
import XCTest

@testable import OkouCore

private let quarantine = "com.apple.quarantine"

final class DesktopInstallLocationTests: XCTestCase {
  func testBundleOnAMountedDiskImageIsOnAReadOnlyVolume() throws {
    let contents = try temporaryDirectory()
    let bundle = contents.appendingPathComponent("Okou.app")
    try writeBundle(at: bundle, version: "1.27.0")
    let image = try temporaryDirectory().appendingPathComponent("Okou.dmg")
    try runCommand(
      "/usr/bin/hdiutil", "create", "-quiet", "-format", "UDZO", "-volname", "Okou",
      "-srcfolder", contents.path, image.path)
    let mount = try temporaryDirectory()
    try runCommand(
      "/usr/bin/hdiutil", "attach", image.path, "-quiet", "-readonly", "-nobrowse", "-noautoopen",
      "-mountpoint", mount.path)
    // Teardown blocks run last-in first-out, so the image detaches before its mount point is
    // removed. A failed detach leaves the read-only mount in place rather than deleting into it.
    addTeardownBlock { try runCommand("/usr/bin/hdiutil", "detach", mount.path, "-force") }

    XCTAssertTrue(
      DesktopInstallLocation.isOnReadOnlyVolume(mount.appendingPathComponent("Okou.app")))
    XCTAssertFalse(DesktopInstallLocation.isOnReadOnlyVolume(bundle))
  }

  func testPlanOpensTheInstalledCopyOnlyWhenItIsAtLeastAsNew() {
    XCTAssertEqual(
      DesktopInstallLocation.plan(runningVersion: "1.20.1", installedVersion: nil), .install)
    XCTAssertEqual(
      DesktopInstallLocation.plan(runningVersion: "1.20.1", installedVersion: "0.60.0"), .install)
    XCTAssertEqual(
      DesktopInstallLocation.plan(runningVersion: "1.20.1", installedVersion: "unreadable"),
      .install)
    XCTAssertEqual(
      DesktopInstallLocation.plan(runningVersion: "1.20.1", installedVersion: "1.20.1"),
      .openInstalled(version: "1.20.1"))
    // Versions compare numerically: 1.10.0 is newer than 1.9.1.
    XCTAssertEqual(
      DesktopInstallLocation.plan(runningVersion: "1.9.1", installedVersion: "1.10.0"),
      .openInstalled(version: "1.10.0"))
  }

  func testInstallReplacesTheExistingCopyWithAnUnquarantinedCopy() throws {
    let root = try temporaryDirectory()
    let source = root.appendingPathComponent("Volume/Okou.app")
    try writeBundle(at: source, version: "1.27.0")
    try setQuarantine(in: source)
    // A plain copy keeps the quarantine attribute, so the assertions below observe its removal.
    let plainCopy = root.appendingPathComponent("Plain.app")
    try FileManager.default.copyItem(at: source, to: plainCopy)
    XCTAssertTrue(try quarantined(plainCopy.appendingPathComponent("Contents/Info.plist")))

    let applications = root.appendingPathComponent("Applications")
    let destination = applications.appendingPathComponent("Okou.app")
    try writeBundle(at: destination, version: "0.60.0")
    let retired = root.appendingPathComponent("Retired.app")
    try DesktopInstallLocation.install(source, at: destination) {
      try FileManager.default.moveItem(at: $0, to: retired)
    }

    XCTAssertEqual(try bundleVersion(of: destination), "1.27.0")
    XCTAssertEqual(try bundleVersion(of: retired), "0.60.0")
    XCTAssertEqual(
      try FileManager.default.contentsOfDirectory(atPath: applications.path), ["Okou.app"])
    XCTAssertEqual(
      try FileManager.default.destinationOfSymbolicLink(
        atPath: destination.appendingPathComponent(
          "Contents/Frameworks/Helper.framework/Versions/Current"
        ).path), "A")
    for path in try paths(in: destination) {
      XCTAssertFalse(try quarantined(path), path.path)
    }
    XCTAssertTrue(try quarantined(source.appendingPathComponent("Contents/Info.plist")))
  }

  func testInstallKeepsTheExistingCopyWhenItCannotBeRetired() throws {
    let root = try temporaryDirectory()
    let source = root.appendingPathComponent("Volume/Okou.app")
    try writeBundle(at: source, version: "1.27.0")
    let applications = root.appendingPathComponent("Applications")
    let destination = applications.appendingPathComponent("Okou.app")
    try writeBundle(at: destination, version: "0.60.0")

    XCTAssertThrowsError(
      try DesktopInstallLocation.install(source, at: destination) { _ in
        throw CocoaError(.fileWriteNoPermission)
      }
    ) { error in
      XCTAssertEqual((error as? CocoaError)?.code, CocoaError.Code.fileWriteNoPermission)
    }
    XCTAssertEqual(try bundleVersion(of: destination), "0.60.0")
    XCTAssertEqual(
      try FileManager.default.contentsOfDirectory(atPath: applications.path), ["Okou.app"])
  }

  private func temporaryDirectory() throws -> URL {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(
      UUID().uuidString)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
    return directory
  }
}

/// A minimal bundle with a framework-style relative symlink, like the frameworks in Okou.app.
private func writeBundle(at bundle: URL, version: String) throws {
  let files = FileManager.default
  let contents = bundle.appendingPathComponent("Contents")
  let framework = contents.appendingPathComponent("Frameworks/Helper.framework")
  try files.createDirectory(
    at: framework.appendingPathComponent("Versions/A"), withIntermediateDirectories: true)
  try Data("helper".utf8).write(to: framework.appendingPathComponent("Versions/A/Helper"))
  try files.createSymbolicLink(
    atPath: framework.appendingPathComponent("Versions/Current").path, withDestinationPath: "A")
  let info = try PropertyListSerialization.data(
    fromPropertyList: ["CFBundleShortVersionString": version], format: .xml, options: 0)
  try info.write(to: contents.appendingPathComponent("Info.plist"))
}

private func bundleVersion(of bundle: URL) throws -> String? {
  let data = try Data(contentsOf: bundle.appendingPathComponent("Contents/Info.plist"))
  let info = try PropertyListSerialization.propertyList(from: data, format: nil)
  return (info as? [String: Any])?["CFBundleShortVersionString"] as? String
}

/// The bundle and everything inside it, without following symlinks.
private func paths(in bundle: URL) throws -> [URL] {
  let entries = try XCTUnwrap(
    FileManager.default.enumerator(at: bundle, includingPropertiesForKeys: nil))
  return [bundle] + entries.compactMap { $0 as? URL }
}

/// Quarantines the bundle, its directories and its files, as a downloaded disk image would.
private func setQuarantine(in bundle: URL) throws {
  let value = Array("0083;00000000;Safari;".utf8)
  for path in try paths(in: bundle) {
    if try path.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink == true { continue }
    let result = value.withUnsafeBytes {
      setxattr(path.path, quarantine, $0.baseAddress, $0.count, 0, XATTR_NOFOLLOW)
    }
    guard result == 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
  }
}

private func quarantined(_ path: URL) throws -> Bool {
  if getxattr(path.path, quarantine, nil, 0, 0, XATTR_NOFOLLOW) >= 0 { return true }
  guard errno == ENOATTR else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
  return false
}

private func runCommand(_ executable: String, _ arguments: String...) throws {
  let process = Process()
  process.executableURL = URL(fileURLWithPath: executable)
  process.arguments = arguments
  try process.run()
  process.waitUntilExit()
  guard process.terminationStatus == 0 else {
    throw DesktopFailure(
      "command_failed",
      "\(executable) \(arguments.joined(separator: " ")) exited with \(process.terminationStatus)")
  }
}
