import Foundation
import XCTest

@testable import ChatData

final class ModelSelectionTests: XCTestCase {
  func testSavedPersonalPreferencePreservesReconnectAndPlanRestriction() throws {
    for availability in [nil, "available", "reconnect_required", "plan_restricted"] {
      let option = try decodeModel(availability: availability)
      XCTAssertTrue(option.hasUsableRoute(), availability ?? "omitted")
    }
    let unknown = try decodeModel(availability: "unknown")
    XCTAssertFalse(unknown.hasUsableRoute())
  }

  func testSubscriptionPriorityUsesItsOwnCapability() throws {
    let offered = try decodeModel(
      availability: "reconnect_required",
      tiers: ["priority"]
    )
    let absent = try decodeModel(availability: nil, tiers: nil)
    XCTAssertTrue(offered.supportsServiceTier("priority"))
    XCTAssertFalse(offered.supportsServiceTier("unsupported"))
    XCTAssertFalse(absent.supportsServiceTier("priority"))
  }

  func testAutoHasNoSubscriptionServiceTier() throws {
    let auto = try decodeModel(
      availability: nil, id: "auto", name: "Auto", provider: "built-in")
    XCTAssertNil(auto.selectedModel)
    XCTAssertTrue(auto.hasUsableRoute())
    XCTAssertFalse(auto.supportsServiceTier("priority"))
  }

  private func decodeModel(
    availability: String?, id: String = "gpt-5.6-sol",
    name: String = "GPT 5.6 Sol", provider: String = "codex",
    tiers: [String]? = nil
  ) throws -> UserModelsResponse.Model {
    let availabilityJSON = availability.map { #","availability":"\#($0)""# } ?? ""
    let tiersJSON =
      tiers.map { values in
        let joined = values.map { "\"\($0)\"" }.joined(separator: ",")
        return #","tiers":[\#(joined)]"#
      } ?? ""
    let json =
      #"{"id":"\#(id)","name":"\#(name)","provider":"\#(provider)"\#(availabilityJSON)\#(tiersJSON)}"#
    return try APIClient.decoder().decode(UserModelsResponse.Model.self, from: Data(json.utf8))
  }
}
