import Foundation

/// Keep the installation identity and the account in the same profile.
/// Ad hoc builds on a shared Mac cannot reliably open each other's Keychain items.
public struct DesktopProfile {
  public let directory: URL
  public let keychainService: String

  public init(directory: URL, bundleIdentifier: String, previewID: String?) throws {
    let service = "\(bundleIdentifier).native-auth"
    guard bundleIdentifier == "ai.okou.desktop.dev", let previewID else {
      self.directory = directory
      keychainService = service
      return
    }
    guard let id = UUID(uuidString: previewID)?.uuidString.lowercased() else {
      throw DesktopFailure(
        "invalid_configuration", "Expected a UUID for the Desktop preview profile")
    }
    self.directory = directory.appendingPathComponent("Previews").appendingPathComponent(id)
    keychainService = "\(service).\(id)"
  }
}
