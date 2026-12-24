import ChatData
import Foundation
import Testing

@Test func remoteDeviceApprovalBindsItsChatAndPreservesTheEncodedReason() throws {
  let web = try #require(URL(string: "https://app.okou.ai"))
  let thread = "a0000000-0000-4000-8000-000000000001"
  let device = "b0000000-0000-4000-8000-000000000001"
  let actionID = "c0000000-0000-4000-8000-000000000001"
  let url =
    "\(web)/chats/\(thread)?remoteConnectionApproval=\(device)&reason=Check+build+%2B+test+logs&actionId=\(actionID)&callbackPrompt=Continue+checking+logs&threadId=\(thread)"
  let action = try #require(
    ChatRemoteDeviceApprovalAction.parse(url, webURL: web, threadID: thread))
  #expect(action.service == nil)
  for scope in ["control", "network", "forward", "exec"] {
    let scoped = try #require(
      ChatRemoteDeviceApprovalAction.parse(
        url + "&remoteService=" + scope, webURL: web, threadID: thread))
    #expect(scoped.service == (["network", "forward"].contains(scope) ? .network : .control))
  }
  for suffix in ["unknown", "", "control&remoteService=network"] {
    #expect(
      ChatRemoteDeviceApprovalAction.parse(
        url + "&remoteService=" + suffix, webURL: web, threadID: thread) == nil)
  }
  #expect(action.id.uuidString.lowercased() == actionID)
  #expect(action.threadID.uuidString.lowercased() == thread)
  #expect(action.deviceID.uuidString.lowercased() == device)
  #expect(action.reason == "Check build + test logs")
  #expect(action.callbackPrompt == "Continue checking logs")
  #expect(ChatRemoteDeviceApprovalAction.parse(url, webURL: web, threadID: actionID) == nil)
  for (source, replacement) in [
    ("app.okou.ai", "example.invalid"), ("threadId=" + thread, "threadId=" + device),
    ("actionId=", "missing="), ("reason=", "untrusted=")
  ] {
    let invalid = url.replacingOccurrences(of: source, with: replacement)
    #expect(ChatRemoteDeviceApprovalAction.parse(invalid, webURL: web, threadID: thread) == nil)
  }
}

@Test func computerControlChoicesRespectDirectoryDurations() throws {
  func choices(_ fields: String = "") throws -> [ChatRemoteDevices.Policy] {
    let json = """
      {
        "id": "b0000000-0000-4000-8000-000000000001",
        "displayName": "Device", "accessAllowed": false, "accessExpiresAt": null,
        "connections": []\(fields)
      }
      """
    return try JSONDecoder().decode(ChatRemoteDevice.self, from: Data(json.utf8)).availablePolicies
  }

  let control = #","services":[{"service":"exec","action":"ask","expiresAt":null}]"#
  #expect(try choices(control + #","accessDurations":["1h"]"#) == [.oneHour, .denied])
  #expect(try choices(control + #","accessDurations":[]"#) == [.denied])
  #expect(try choices(control) == [.oneHour, .twentyFourHours, .sevenDays, .always, .denied])
  // A directory device without service policies omits `services`.
  #expect(try choices() == [.oneHour, .twentyFourHours, .sevenDays, .always, .denied])
}

@Test func singleApprovalRequiresEveryUnexpiredGrantInItsOwnScope() throws {
  let web = try #require(URL(string: "https://app.invalid"))
  let thread = UUID()
  let device = UUID()
  func action(_ service: String) throws -> ChatRemoteDeviceApprovalAction {
    let link =
      "/chats/\(thread)?remoteConnectionApproval=\(device)&remoteService=\(service)&reason=Build&actionId=\(UUID())"
    return try #require(
      ChatRemoteDeviceApprovalAction.parse(link, webURL: web, threadID: thread.uuidString))
  }
  let control = try action("control")
  let network = try action("network")
  let json = """
    {"id":"\(device)","displayName":"Build Mac","connections":[],"accessDurations":["1h"],
     "services":[{"service":"exec","action":"allow","expiresAt":null},
       {"service":"fs","action":"ask","expiresAt":null},
       {"service":"forward","action":"allow","expiresAt":"2020-01-01T00:00:00Z"}]}
    """
  let decoder = JSONDecoder()
  decoder.dateDecodingStrategy = .iso8601
  let mac = try decoder.decode(ChatRemoteDevice.self, from: Data(json.utf8))
  let expiration = Date(timeIntervalSince1970: 1_577_836_800)
  #expect(mac.hasAccess(for: network, at: expiration.addingTimeInterval(-1)))
  #expect(!mac.hasAccess(for: network, at: expiration))
  #expect(network.choices(in: [mac]) == [.oneHour])
  #expect(control.choices(in: [mac]) == [.oneHour])
}

@Test func batchApprovalMatchesOnlyItsOriginThreadAndServices() throws {
  let web = try #require(URL(string: "https://app.okou.ai"))
  let thread = UUID().uuidString
  let device = UUID()
  let items = """
    [{"deviceId":"\(device)","service":"network","reason":"Test + check","operations":["forward"]}]
    """
  var link = URLComponents()
  link.path = "/remote/permissions/batch"
  link.queryItems = [
    URLQueryItem(name: "actionId", value: UUID().uuidString),
    URLQueryItem(name: "threadId", value: thread),
    URLQueryItem(name: "callbackPrompt", value: "Continue"),
    URLQueryItem(name: "items", value: items)
  ]
  let value = try #require(link.string).replacingOccurrences(of: "+", with: "%2B")
  let action = try #require(
    ChatRemoteDeviceApprovalAction.parse(value, webURL: web, threadID: thread))
  #expect(action.batch?.items.first?.reason == "Test + check")
  #expect(action.batch?.items.first?.deviceId == device)
  #expect(
    ChatRemoteDeviceApprovalAction.parse(value, webURL: web, threadID: UUID().uuidString) == nil)
  let invalid = value.replacingOccurrences(of: "forward", with: "exec")
  #expect(ChatRemoteDeviceApprovalAction.parse(invalid, webURL: web, threadID: thread) == nil)
}

@Test func remoteBatchIntersectsOnlyOutstandingDurationsAndRecognizesCompletion() throws {
  let web = try #require(URL(string: "https://app.okou.ai"))
  let thread = UUID().uuidString
  let first = UUID()
  let second = UUID()
  let items = """
    [{"deviceId":"\(first)","service":"control","reason":"Build","operations":["exec"]},
     {"deviceId":"\(second)","service":"network","reason":"Preview","operations":["forward"]}]
    """
  var link = URLComponents()
  link.path = "/remote/permissions/batch"
  link.queryItems = [
    URLQueryItem(name: "actionId", value: UUID().uuidString),
    URLQueryItem(name: "threadId", value: thread),
    URLQueryItem(name: "callbackPrompt", value: "Continue"),
    URLQueryItem(name: "items", value: items)
  ]
  let value = try #require(link.string)
  let action = try #require(
    ChatRemoteDeviceApprovalAction.parse(value, webURL: web, threadID: thread))
  func devices(_ control: String, _ forward: String) throws -> [ChatRemoteDevice] {
    let json = """
      [{"id":"\(first)","displayName":"Build","connections":[],"accessDurations":["1h"],
        "accessAllowed":\(control == "allow"),"accessExpiresAt":null,
        "services":[{"service":"exec","action":"\(control)","expiresAt":null}]},
       {"id":"\(second)","displayName":"Preview","connections":[],"accessDurations":["1h","14d","30d"],
        "accessAllowed":\(forward == "allow"),"accessExpiresAt":null,
        "services":[{"service":"forward","action":"\(forward)","expiresAt":null}]}]
      """
    return try JSONDecoder().decode([ChatRemoteDevice].self, from: Data(json.utf8))
  }
  #expect(try action.choices(in: devices("ask", "ask")) == [.oneHour])
  #expect(
    try action.choices(in: devices("allow", "ask")) == [.oneHour, .fourteenDays, .thirtyDays])
  #expect(try action.choices(in: devices("deny", "ask")).isEmpty)
  #expect(try action.batchGranted(in: devices("allow", "allow")))
}
