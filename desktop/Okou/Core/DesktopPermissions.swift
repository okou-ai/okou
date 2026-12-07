import ApplicationServices
import CoreGraphics
import Foundation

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
  private let promptScreenRecording: @Sendable () -> Void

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
        _ = CGRequestScreenCaptureAccess()
      })
  }

  init(
    read: @escaping @Sendable () -> Snapshot,
    promptAccessibility: @escaping @Sendable () -> Void = {},
    promptScreenRecording: @escaping @Sendable () -> Void = {}
  ) {
    self.read = read
    self.promptAccessibility = promptAccessibility
    self.promptScreenRecording = promptScreenRecording
  }

  public func state() -> JSONValue {
    read().json
  }

  public func request(screenRecording: Bool) -> JSONValue {
    if screenRecording {
      promptScreenRecording()
    } else {
      promptAccessibility()
    }
    return read().json
  }
}
