import Foundation

public enum ChatPermissionAction {
  public enum Action: String, Codable, Sendable { case allow, deny }
}
