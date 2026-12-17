import Darwin
import Foundation
import Security

public enum AntigravityCredentialSource: String, Sendable, Equatable {
  case keychain
  case file
}

public struct AntigravityLocalCredential: Sendable, Equatable {
  public let refreshToken: String
  public let source: AntigravityCredentialSource

  public init(refreshToken: String, source: AntigravityCredentialSource) {
    self.refreshToken = refreshToken
    self.source = source
  }
}

public struct AntigravitySubscriptionSyncOutcome: Sendable, Equatable {
  public let accountId: String
  public let accountEmail: String?
  public let planType: String?
  public let created: Bool
  public let source: AntigravityCredentialSource

  public init(
    accountId: String,
    accountEmail: String?,
    planType: String?,
    created: Bool,
    source: AntigravityCredentialSource
  ) {
    self.accountId = accountId
    self.accountEmail = accountEmail
    self.planType = planType
    self.created = created
    self.source = source
  }
}

public enum KeychainReadResult: Sendable, Equatable {
  case found(Data)
  case notFound
  case accessDenied(OSStatus)
  case failure(OSStatus)
}

/// Scans local `agy` OAuth credentials from the macOS Keychain first, then falls back
/// to `~/.gemini/antigravity-cli/antigravity-oauth-token`.
public struct AntigravityCredentialScanner: Sendable {
  public static let keychainService = "gemini"
  public static let keychainAccount = "antigravity"
  public static let relativeCredentialPath = ".gemini/antigravity-cli/antigravity-oauth-token"
  private static let goKeyringBase64Prefix = "go-keyring-base64:"
  private static let placeholderRefreshToken = "okou-antigravity-local-refresh-placeholder"
  private static let maxCredentialFileBytes: Int64 = 64 * 1024

  private let readKeychain: @Sendable () -> KeychainReadResult
  private let credentialFileURL: URL

  public init(
    credentialFileURL: URL = FileManager.default.homeDirectoryForCurrentUser
      .appendingPathComponent(AntigravityCredentialScanner.relativeCredentialPath),
    readKeychain: @escaping @Sendable () -> KeychainReadResult = {
      AntigravityCredentialScanner.readKeychainItem()
    }
  ) {
    self.credentialFileURL = credentialFileURL
    self.readKeychain = readKeychain
  }

  public static func readKeychainItem(
    service: String = keychainService,
    account: String = keychainAccount
  ) -> KeychainReadResult {
    let query: [String: Any] = [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: account,
      kSecReturnData as String: kCFBooleanTrue as Any,
      kSecMatchLimit as String: kSecMatchLimitOne,
    ]
    var result: CFTypeRef?
    let status = SecItemCopyMatching(query as CFDictionary, &result)
    switch status {
    case errSecSuccess:
      guard let data = result as? Data else {
        return .failure(errSecDecode)
      }
      return .found(data)
    case errSecItemNotFound:
      return .notFound
    case errSecAuthFailed, errSecUserCanceled, errSecInteractionNotAllowed:
      return .accessDenied(status)
    default:
      return .failure(status)
    }
  }

  public static func decodeKeychainPayload(_ data: Data) -> Data {
    guard let text = String(data: data, encoding: .utf8),
      text.hasPrefix(goKeyringBase64Prefix),
      let decoded = Data(base64Encoded: String(text.dropFirst(goKeyringBase64Prefix.count)))
    else {
      return data
    }
    return decoded
  }

  public static func extractRefreshToken(from data: Data) throws -> String {
    let payload: JSONValue
    do {
      payload = try JSONDecoder().decode(JSONValue.self, from: data)
    } catch {
      throw DesktopFailure(
        "invalid_credential",
        "Local agy credentials could not be parsed. Sign in with agy again.")
    }
    guard case .object(let root) = payload else {
      throw DesktopFailure(
        "invalid_credential",
        "Local agy credentials have an unexpected format. Sign in with agy again.")
    }
    let rawToken: String? = {
      if let nested = root["token"]?.object,
        let value = nested["refresh_token"]?.string?.trimmingCharacters(
          in: .whitespacesAndNewlines),
        !value.isEmpty
      {
        return value
      }
      if let value = root["refresh_token"]?.string?.trimmingCharacters(
        in: .whitespacesAndNewlines),
        !value.isEmpty
      {
        return value
      }
      return nil
    }()
    guard let refreshToken = rawToken, refreshToken != placeholderRefreshToken else {
      throw DesktopFailure(
        "invalid_credential",
        "No valid agy refresh token was found. Sign in with agy on this Mac first.")
    }
    return refreshToken
  }

  public func scan() throws -> AntigravityLocalCredential {
    let keychainFailureStatus: OSStatus?
    switch readKeychain() {
    case .found(let data):
      let refreshToken = try Self.extractRefreshToken(from: Self.decodeKeychainPayload(data))
      return AntigravityLocalCredential(refreshToken: refreshToken, source: .keychain)
    case .accessDenied:
      throw DesktopFailure(
        "keychain_access_denied",
        "Keychain access was denied. Allow Okou to read the \"\(Self.keychainService)\" Keychain item and try again."
      )
    case .notFound:
      keychainFailureStatus = nil
    case .failure(let status):
      keychainFailureStatus = status
    }

    if let credential = try scanCredentialFile() {
      return credential
    }
    if let status = keychainFailureStatus {
      throw DesktopFailure(
        "keychain_error",
        "Unable to read local agy credentials from Keychain (status \(status)).")
    }
    throw DesktopFailure(
      "not_found",
      "No local agy subscription was found. Sign in with agy on this Mac first.")
  }

  private func scanCredentialFile() throws -> AntigravityLocalCredential? {
    let attributes: [FileAttributeKey: Any]
    do {
      attributes = try FileManager.default.attributesOfItem(atPath: credentialFileURL.path)
    } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
      return nil
    } catch {
      let nsError = error as NSError
      if nsError.domain == NSCocoaErrorDomain && nsError.code == NSFileReadNoSuchFileError {
        return nil
      }
      if nsError.domain == NSPOSIXErrorDomain && nsError.code == Int(ENOENT) {
        return nil
      }
      throw DesktopFailure(
        "file_read_error",
        "Unable to read local agy credentials file: \(error.localizedDescription)")
    }

    if let fileType = attributes[.type] as? FileAttributeType {
      if fileType == .typeSymbolicLink {
        throw DesktopFailure(
          "invalid_credential", "Refusing to read symlinked agy credential file.")
      }
      if fileType != .typeRegular {
        throw DesktopFailure(
          "invalid_credential", "Local agy credential path is not a regular file.")
      }
    }
    if let size = attributes[.size] as? NSNumber, size.int64Value > Self.maxCredentialFileBytes {
      throw DesktopFailure("invalid_credential", "Local agy credential file is too large.")
    }

    let data: Data
    do {
      data = try Data(contentsOf: credentialFileURL)
    } catch {
      throw DesktopFailure(
        "file_read_error",
        "Unable to read local agy credentials file: \(error.localizedDescription)")
    }
    let refreshToken = try Self.extractRefreshToken(from: data)
    return AntigravityLocalCredential(refreshToken: refreshToken, source: .file)
  }
}

/// Scans local `agy` credentials and writes them to Okou as the current user's Antigravity subscription.
public struct AntigravitySubscriptionSyncer: Sendable {
  private let api: APIClient
  private let scanner: AntigravityCredentialScanner
  private let tokenProvider: @Sendable (Bool) async throws -> String

  public init(
    api: APIClient,
    scanner: AntigravityCredentialScanner = AntigravityCredentialScanner(),
    tokenProvider: @escaping @Sendable (Bool) async throws -> String
  ) {
    self.api = api
    self.scanner = scanner
    self.tokenProvider = tokenProvider
  }

  public func sync() async throws -> AntigravitySubscriptionSyncOutcome {
    let scanner = self.scanner
    // Keychain reads may present a macOS permission dialog; keep them off the main actor.
    let credential = try await Task.detached(priority: .userInitiated) {
      try scanner.scan()
    }.value
    try Task.checkCancellation()

    let response = try await api.authenticatedRequest(
      ApiRoutes.personalModelProviderUpsert,
      body: .object([
        "type": .string("antigravity"),
        "secret": .string(credential.refreshToken),
      ]),
      timeout: 30,
      tokenProvider: tokenProvider)

    switch response.status {
    case 200, 201:
      let result = try response.decode(PersonalModelProviderUpsertResult.self)
      return AntigravitySubscriptionSyncOutcome(
        accountId: result.provider.id,
        accountEmail: result.provider.accountEmail,
        planType: result.provider.planType,
        created: result.created,
        source: credential.source)
    case 401:
      throw DesktopFailure(
        "unauthenticated", "Sign in and select a workspace before syncing subscriptions.")
    default:
      if let apiError = try? response.decode(ApiError.self),
        !apiError.error.message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
      {
        throw DesktopFailure("sync_failed", apiError.error.message)
      }
      throw DesktopFailure(
        "sync_failed",
        "Unable to sync Antigravity subscription (HTTP \(response.status)).")
    }
  }
}
