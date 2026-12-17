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
  #expect(try choices(control) == ChatRemoteDevices.Policy.allCases)
  // A directory device without service policies omits `services`.
  #expect(try choices() == ChatRemoteDevices.Policy.allCases)
}
