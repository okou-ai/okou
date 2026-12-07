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

  public func state() -> JSONValue {
    read().json
  }

  public func request(screenRecording: Bool) async -> JSONValue {
    if screenRecording {
      await promptScreenRecording()
    } else {
      promptAccessibility()
    }
    return read().json
  }
}
