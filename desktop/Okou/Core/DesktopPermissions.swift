import ApplicationServices
import CoreGraphics
import Foundation
import ScreenCaptureKit

/// Reads and prompts for macOS Accessibility and Screen Recording permissions in-process.
public struct DesktopPermissions: Sendable {
  public struct Snapshot: Sendable, Equatable {
    public let accessibility: Bool
    public let screenRecording: Bool

    public init(accessibility: Bool, screenRecording: Bool) {
      self.accessibility = accessibility
      self.screenRecording = screenRecording
    }

    public var json: JSONValue {
      .object([
        "accessibility": .bool(accessibility),
        "screenRecording": .bool(screenRecording),
      ])
    }
  }

  /// Keep revocation checks while the host serves. A permission prompt gets
  /// a short fast window even when the user chose to stay offline.
  public static func checkInterval(
    hostActive: Bool, wantsOnline: Bool, granted: Bool, prompting: Bool, observesPrivacy: Bool
  ) -> Duration? {
    if hostActive { return .seconds(5) }
    if granted { return nil }
    if prompting { return .seconds(1) }
    guard wantsOnline else { return nil }
    return .seconds(observesPrivacy ? 300 : 5)
  }

  private let read: @Sendable () -> Snapshot
  private let promptAccessibility: @Sendable () -> Void
  private let promptScreenRecording: @Sendable () async -> Void

  public init() {
    self.init(
      read: {
        Snapshot(
          accessibility: AXIsProcessTrusted(),
          screenRecording: CGPreflightScreenCaptureAccess())
      },
      promptAccessibility: {
        let options = ["AXTrustedCheckOptionPrompt": true] as CFDictionary
        _ = AXIsProcessTrustedWithOptions(options)
      },
      promptScreenRecording: {
        // On macOS 15+, CGRequestScreenCaptureAccess() alone returns denied without
        // prompting or registering the app in Privacy & Security -> Screen Recording.
        // Querying SCShareableContent triggers the native Screen Recording prompt and
        // registers the app in System Settings.
        _ = CGRequestScreenCaptureAccess()
        _ = try? await SCShareableContent.excludingDesktopWindows(
          false, onScreenWindowsOnly: true)
      })
  }

  init(
    read: @escaping @Sendable () -> Snapshot,
    promptAccessibility: @escaping @Sendable () -> Void = {},
    promptScreenRecording: @escaping @Sendable () async -> Void = {}
  ) {
    self.read = read
    self.promptAccessibility = promptAccessibility
    self.promptScreenRecording = promptScreenRecording
  }

  @concurrent public func state() async -> JSONValue {
    read().json
  }

  @concurrent public func request(screenRecording: Bool) async {
    if screenRecording {
      await promptScreenRecording()
    } else {
      promptAccessibility()
    }
  }
}
