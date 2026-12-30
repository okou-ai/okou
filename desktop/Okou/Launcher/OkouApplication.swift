import Foundation
import OkouNative

// Preserve the app executable and its dSYM. Electron owns NSApplication,
// its delegate and its event loop.
@main
struct OkouApplication {
  static func main() {
    unsetenv("NODE_OPTIONS")
    unsetenv("ELECTRON_RUN_AS_NODE")
    exit(ElectronMain(CommandLine.argc, CommandLine.unsafeArgv))
  }
}

@MainActor private var desktop: NativeDesktop?

/// Only the app's main-thread Node-API binding can start or drive the native services.
@_cdecl("okou_dispatch")
public func dispatchDesktop(
  _ command: UnsafePointer<CChar>, _ value: UnsafePointer<CChar>,
  _ publish: @escaping @Sendable @convention(c) (UnsafePointer<CChar>) -> Void
) {
  let command = String(cString: command)
  let value = String(cString: value)
  MainActor.assumeIsolated {
    if command == "start", desktop == nil {
      desktop = NativeDesktop { message in message.withCString { publish($0) } }
    }
    desktop?.receive(command, value: value)
  }
}
