struct ThreadModelSelection: Codable, Equatable, Sendable {
  let model: String?
  let serviceTier: String?
  let reasoningEffort: String?
}

/// Resolves saved preferences into settings for a new thread without side effects.
func resolveThreadModelSelection(userModels: UserModelsResponse) -> ThreadModelSelection {
  let preference = userModels.preference
  let savedModel = ChatModelSelection.normalized(preference.selectedModel)
  // Without a usable saved selection, the thread uses Auto (a nil model).
  let model = savedModel.flatMap { model in
    userModels.models.contains { $0.selectedModel == model && $0.hasUsableRoute() }
      ? model : nil
  }
  let serviceTier = preference.serviceTier.flatMap { tier in
    model != nil
      && userModels.models.contains {
        $0.selectedModel == model && $0.supportsServiceTier(tier)
      }
      ? tier : nil
  }
  return ThreadModelSelection(
    model: model,
    serviceTier: serviceTier,
    reasoningEffort: model.flatMap { preference.modelSettings?[$0]?.effort })
}
