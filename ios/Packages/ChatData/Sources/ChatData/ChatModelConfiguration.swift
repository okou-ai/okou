import ChatDomain
import Foundation

public struct ChatModelSelection: Codable, Equatable, Sendable {
  public var model: String?
  public var serviceTier: String?
  public var modelSettings: [String: ThreadModelSetting]

  public init(
    model: String? = nil, serviceTier: String? = nil,
    modelSettings: [String: ThreadModelSetting] = [:]
  ) {
    self.model = Self.normalized(model)
    self.serviceTier = serviceTier
    self.modelSettings = modelSettings
  }

  public init(thread: ChatThread) {
    self.init(
      model: thread.selectedModel, serviceTier: thread.serviceTier,
      modelSettings: thread.modelSettings)
  }

  static func normalized(_ model: String?) -> String? {
    model == "auto" || model == "okou-1.0" ? nil : model
  }
}

public struct ModelPreference: Decodable, Sendable {
  public let selectedModel: String?
  public let serviceTier: String?
  public let modelSettings: [String: ThreadModelSetting]?
}

public struct UserModelsResponse: Decodable, Sendable {
  public let preference: ModelPreference
  public let models: [Model]
  let providerClis: [String: ProviderCLI]?

  struct ProviderCLI: Decodable, Sendable {
    let name: String
    let version: String
  }

  public struct Model: Decodable, Identifiable, Sendable {
    public let id: String
    public let name: String
    public let provider: String
    public let availability: String?
    public let efforts: [String]?
    public let defaultEffort: String?
    public let tiers: [String]?
    public let fastMultiplier: Double?

    public var selectedModel: String? { ChatModelSelection.normalized(id) }
    public var effectiveAvailability: String { availability ?? "available" }
    public var subscriptionType: PersonalSubscriptionType? {
      switch provider {
      case "claude": .claude
      case "codex": .codex
      case "antigravity": .antigravity
      case "grok": .grok
      default: nil
      }
    }
    public var isConfigurable: Bool {
      ["available", "reconnect_required"].contains(effectiveAvailability)
    }
    public func hasUsableRoute() -> Bool {
      isConfigurable || effectiveAvailability == "plan_restricted"
    }
    public func supportsServiceTier(_ tier: String) -> Bool {
      subscriptionType == .codex && selectedModel != nil && tier == "priority"
        && tiers?.contains(tier) == true
    }
  }
}

/// A projection of canonical API metadata. It owns no personal credentials or quota reads.
public struct ChatModelConfiguration: Sendable {
  public private(set) var preference: ModelPreference
  public let models: [UserModelsResponse.Model]
  public let providerLabels: [String: String]
  public private(set) var switches: [String: Bool]

  public init(userModels: UserModelsResponse, switches: [String: Bool]) {
    self.preference = userModels.preference
    self.models = userModels.models.filter {
      ($0.provider == "built-in" || $0.subscriptionType != nil) && $0.hasUsableRoute()
    }
    self.providerLabels = userModels.providerClis?.mapValues { "\($0.name) \($0.version)" } ?? [:]
    self.switches = switches
  }

  public func withSwitches(_ switches: [String: Bool]) -> ChatModelConfiguration {
    var updated = self
    updated.switches = switches
    return updated
  }

  public func withPreference(_ preference: ModelPreference) -> ChatModelConfiguration {
    var updated = self
    updated.preference = preference
    return updated
  }

  public var canLinkSubscriptions: Bool {
    switches["subscriptionLinkingEntry"] == true
  }

  public func name(_ model: String?) -> String {
    guard let model = ChatModelSelection.normalized(model) else { return "Okou" }
    return models.first(where: { $0.selectedModel == model })?.name ?? model
  }

  public func fastMultiplier(_ model: String?) -> Double? {
    guard let model = ChatModelSelection.normalized(model) else { return nil }
    return models.first(where: { $0.selectedModel == model })?.fastMultiplier
  }

  public func row(for selection: ChatModelSelection) -> UserModelsResponse.Model? {
    models.first { $0.selectedModel == selection.model }
  }

  public var defaultSelection: ChatModelSelection {
    let raw = ChatModelSelection.normalized(preference.selectedModel)
    let model = raw.flatMap { id in
      models.contains { $0.selectedModel == id } ? id : nil
    }
    let selection = ChatModelSelection(model: model, modelSettings: preference.modelSettings ?? [:])
    return ChatModelSelection(
      model: model,
      serviceTier: preference.serviceTier == "priority"
        && row(for: selection)?.supportsServiceTier("priority") == true ? "priority" : nil,
      modelSettings: selection.modelSettings)
  }

  public func resolved(_ selection: ChatModelSelection) -> ChatModelSelection {
    var result = selection
    if row(for: result)?.supportsServiceTier("priority") != true { result.serviceTier = nil }
    return result
  }

  public func efforts(for selection: ChatModelSelection) -> [String] {
    guard selection.model != nil, let row = row(for: selection), row.isConfigurable else {
      return []
    }
    return row.efforts ?? []
  }

  public func effectiveEffort(for selection: ChatModelSelection) -> String? {
    let choices = efforts(for: selection)
    if let model = selection.model, let saved = selection.modelSettings[model]?.effort,
      choices.contains(saved)
    {
      return saved
    }
    guard let row = row(for: selection), let defaultEffort = row.defaultEffort,
      choices.contains(defaultEffort)
    else { return nil }
    return defaultEffort
  }

  public func canUseFast(_ selection: ChatModelSelection) -> Bool {
    row(for: selection).map { $0.isConfigurable && $0.supportsServiceTier("priority") } ?? false
  }

  public func requestedEffort(for selection: ChatModelSelection) -> String? {
    guard let model = selection.model, let saved = selection.modelSettings[model]?.effort,
      efforts(for: selection).contains(saved)
    else { return nil }
    return saved
  }
}

public struct ChatModelService: Sendable {
  private let client: APIClient
  public init(client: APIClient) { self.client = client }

  public func userModels() async throws -> UserModelsResponse {
    try await client.request("/api/v2/models")
  }
  public func featureSwitches() async throws -> SidebarFeatureSwitches {
    try await client.request("/api/feature-switches/enabled")
  }

  public func load() async throws -> ChatModelConfiguration {
    async let userModels = self.userModels()
    async let features = featureSwitches()
    return try await ChatModelConfiguration(
      userModels: userModels, switches: features.effectiveSwitches)
  }
  public func selection(threadID: String) async throws -> ChatModelSelection {
    let metadata: ThreadMetadata = try await client.request(
      "/api/chat-threads/\(threadID)/metadata")
    return ChatModelSelection(
      model: metadata.selectedModel, serviceTier: metadata.serviceTier,
      modelSettings: metadata.modelSettings ?? [:])
  }
  public func save(
    _ selection: ChatModelSelection, effort: String?, threadID: String
  ) async throws {
    let body = SelectionBody(
      model: selection.model, reasoningEffort: effort,
      codexServiceTier: selection.serviceTier == "priority" ? "fast" : nil)
    try await client.data(
      "/api/chat-threads/\(threadID)/model-selection", method: "POST",
      body: JSONEncoder().encode(body))
  }
  public func saveDefault(_ selection: ChatModelSelection, effort: String?) async throws
    -> ModelPreference
  {
    struct Body: Encodable {
      let selectedModel: String?
      let serviceTier: String?
      let modelSettingsPatch: ThreadModelSettingsPatch?
      enum Keys: String, CodingKey { case selectedModel, serviceTier, modelSettingsPatch }
      func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: Keys.self)
        try c.encode(selectedModel, forKey: .selectedModel)
        try c.encode(serviceTier, forKey: .serviceTier)
        try c.encodeIfPresent(modelSettingsPatch, forKey: .modelSettingsPatch)
      }
    }
    return try await client.request(
      "/api/user-model-preference", method: "PUT",
      body: JSONEncoder().encode(
        Body(
          selectedModel: selection.model, serviceTier: selection.serviceTier,
          modelSettingsPatch: selection.model.flatMap { model in
            effort.map { .init(model: model, effort: $0) }
          })))
  }
  private struct SelectionBody: Encodable {
    let model: String?
    let reasoningEffort: String?
    let codexServiceTier: String?
    enum Keys: String, CodingKey { case model, reasoningEffort, codexServiceTier }
    func encode(to encoder: Encoder) throws {
      var c = encoder.container(keyedBy: Keys.self)
      try c.encode(model, forKey: .model)
      try c.encode(codexServiceTier, forKey: .codexServiceTier)
      try c.encodeIfPresent(reasoningEffort, forKey: .reasoningEffort)
    }
  }
}
