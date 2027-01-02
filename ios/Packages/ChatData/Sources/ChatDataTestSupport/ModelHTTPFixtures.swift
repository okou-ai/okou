import Foundation

/// Synthetic HTTP examples shared by data, native state and presentation tests.
public enum ModelHTTPFixtures {
  public static let threadID = "97000000-0000-4000-8000-000000000001"
  public static let accountID = "97000000-0000-4000-8000-000000000003"
  public static let preference = """
    {"selectedModel":"codex-model","serviceTier":null,"modelSettings":{"codex-model":{"effort":"ultra"},"claude-model":{"effort":"extra"}},"selectedImageModel":null,"updatedAt":null}
    """
  public static let features = """
    {"enabled":["subscriptionLinkingEntry"]}
    """
  public static let userModels = """
    {"preference":\(preference),"providerClis":{
    "codex":{"name":"Codex","version":"1.4.0"},
    "claude":{"name":"Claude Code","version":"2.1.6"},
    "antigravity":{"name":"Antigravity","version":"1.6.2"}},"models":[
    {"id":"auto","name":"Okou","shortName":"Okou","provider":"built-in"},
    {"id":"codex-model","name":"Codex Example","shortName":"Codex","provider":"codex","efforts":["low","medium","high","xhigh","max"],"defaultEffort":"medium","tiers":["priority"],"fastMultiplier":3.75},
    {"id":"claude-model","name":"Claude Example","shortName":"Claude","provider":"claude","efforts":["low","medium","high","extra","max"],"defaultEffort":"high"}]}
    """
  public static let grokPreference = """
    {"selectedModel":"grok-4.7","serviceTier":"priority","modelSettings":{"grok-4.7":{"effort":"xhigh"}},"selectedImageModel":null}
    """
  public static let grokModels = """
    {"preference":\(grokPreference),"providerClis":{"grok":{"name":"Grok Build","version":"2.0.31"}},"models":[
    {"id":"auto","name":"Okou","shortName":"Okou","provider":"built-in"},
    {"id":"grok-4.7","name":"Grok 4.7","shortName":"4.7","provider":"grok","efforts":["low","medium","high","xhigh"],"defaultEffort":"high","tiers":["priority"]},
    {"id":"grok-4.6","name":"Grok 4.6","shortName":"4.6","provider":"grok","efforts":["low","medium","high","xhigh"],"defaultEffort":"high"},
    {"id":"grok-4.5","name":"Grok 4.5","shortName":"4.5","provider":"grok","efforts":["low","medium","high"],"defaultEffort":"high"}]}
    """
  public static let metadata = ChatHTTPResponse.threadMetadata(
    id: threadID, selectedModel: "codex-model", modelSettings: ["codex-model": ["effort": "max"]]
  ).body
  public static let subscriptions = """
    {"modelProviders":[{"id":"\(accountID)","type":"codex-oauth-token","framework":"codex","createdAt":"2030-10-01T00:00:00Z","updatedAt":"2030-10-20T00:00:00Z","isActive":true,"accountEmail":"sample@example.invalid","planType":"pro","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetCredits":2,"subscriptionResetSupported":true,"subscriptionResetCreditsNextExpiresAt":"2030-12-01T00:00:00Z","subscriptionUsage":{"fiveHour":{"usedPercent":20,"remainingPercent":80,"resetAt":"2030-10-20T08:00:00Z","windowSeconds":18000},"weekly":{"usedPercent":70,"remainingPercent":30,"resetAt":"2030-10-25T00:00:00Z","windowSeconds":604800}}}]}
    """
  public static func response(_ request: URLRequest) throws -> ChatHTTPResponse {
    guard let response = matchingResponse(request) else { throw URLError(.unsupportedURL) }
    return response
  }

  public static func matchingResponse(_ request: URLRequest) -> ChatHTTPResponse? {
    guard request.httpMethod == "GET" else { return nil }
    return switch request.url?.path {
    case "/api/v2/models": ChatHTTPResponse(body: userModels)
    case "/api/feature-switches/enabled": ChatHTTPResponse(body: features)
    case "/api/me/model-providers": ChatHTTPResponse(body: subscriptions)
    case "/api/chat-threads/\(threadID)/metadata": ChatHTTPResponse(body: metadata)
    default: nil
    }
  }
}
