import Foundation
import SwiftUI

enum DeviceCheckSession {
  static func make() -> URLSession {
    #if STAGING
      if ProcessInfo.processInfo.environment["OKOU_QA_CONDITIONS"] == "upgrade" {
        let config = URLSessionConfiguration.default
        config.protocolClasses = [UpgradeResponse.self] + (config.protocolClasses ?? [])
        return URLSession(configuration: config)
      }
    #endif
    return .shared
  }
}

#if STAGING
  // Foundation requires this conformance. The protocol has no shared mutable data.
  private final class UpgradeResponse: URLProtocol, @unchecked Sendable {
    override static func canInit(with request: URLRequest) -> Bool {
      request.url?.path == "/api/realtime/token" && request.httpMethod == "GET"
    }
    override static func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
      guard let url = request.url,
        let response = HTTPURLResponse(
          url: url, statusCode: 426, httpVersion: "HTTP/1.1",
          headerFields: ["Content-Type": "application/json"])
      else {
        client?.urlProtocol(self, didFailWithError: URLError(.badURL))
        return
      }
      client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
      client?.urlProtocol(self, didLoad: Data(#"{"error":{"message":"Update required"}}"#.utf8))
      client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
  }

  @MainActor @Observable
  final class DeviceModelWait {
    static let shared = DeviceModelWait()
    var requested = false
    var held = false
    func holdIfRequested() async throws {
      guard requested else { return }
      held = true
      defer {
        held = false
        requested = false
      }
      for _ in 0..<240 where requested { try await Task.sleep(for: .milliseconds(250)) }
    }
  }

  struct DeviceChecks: View {
    let store: WorkspaceStore
    private let gate = DeviceModelWait.shared
    @State private var report = "Trim"
    var body: some View {
      HStack {
        Button(gate.held ? "Held" : gate.requested ? "Asked" : "Hold") {
          gate.requested.toggle()
          if gate.requested { store.requestRefresh(.modelPreference) }
        }
        .accessibilityIdentifier("qa-hold")
        Button(report) {
          guard let reads = store.selectedConversation?.artifacts.reads else { return }
          let start = reads.qaCounts
          NotificationCenter.default.post(
            name: UIApplication.didReceiveMemoryWarningNotification, object: nil)
          Task { @MainActor in
            try? await Task.sleep(for: .seconds(1))
            report = "\(start) to \(reads.qaCounts)"
          }
        }.accessibilityIdentifier("qa-trim")
      }
      .buttonStyle(.borderedProminent)
    }
  }
#endif

#if DEBUG || STAGING
  struct DeviceBenchmark: View {
    @State private var timings = ""
    @State private var counts = ""
    var body: some View {
      VStack(spacing: 18) {
        Button("Measure") {
          timings = DeviceProjection.measure()
          let bytes = DeviceRetention.counts(limit: 32, size: 1_048_576)
          let cards = DeviceRetention.counts(limit: 32, size: 4096)
          let details = DeviceRetention.counts(limit: 64, size: 0)
          counts = "\(bytes) \(cards) \(details)"
        }
        Text("CPU microseconds per pair")
        Text(timings).accessibilityIdentifier("qa-projection")
        Text("Retained / after release / active")
        Text(counts).accessibilityIdentifier("qa-retention")
      }
      .padding()
    }
  }
#endif
