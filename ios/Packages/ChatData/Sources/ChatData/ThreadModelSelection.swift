import Foundation

struct ThreadModelSelection: Codable, Equatable, Sendable {
  let model: String?
  let serviceTier: String?
  let reasoningEffort: String?
}

struct UnavailableChatModel: LocalizedError {
  var errorDescription: String? {
    String(localized: "This model is unavailable. Choose an available model before sending.")
  }
}

/// Entry points without a picker use the same catalog rules as the composer.
func resolveThreadModelSelection(userModels: UserModelsResponse) throws -> ThreadModelSelection {
  let configuration = ChatModelConfiguration(userModels: userModels, switches: [:])
  let selection = configuration.defaultSelection
  guard configuration.row(for: selection)?.effectiveAvailability == "available" else {
    throw UnavailableChatModel()
  }
  return ThreadModelSelection(
    model: selection.model, serviceTier: selection.serviceTier,
    reasoningEffort: configuration.requestedEffort(for: selection))
}
