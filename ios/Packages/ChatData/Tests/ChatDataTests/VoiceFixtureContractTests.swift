import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@MainActor
final class VoiceFixtureContractTests: XCTestCase {
  func testVoicePartsAndDurationsAreValidBeforeRecordingTheAudioUpload() async throws {
    let rows = try XCTUnwrap(
      Bundle.module.url(forResource: "FixtureRouteRequests", withExtension: "json"))
    let examples = try XCTUnwrap(
      JSONSerialization.jsonObject(with: Data(contentsOf: rows)) as? [[String: Any]])
    let path = "/api/voice-io/transcribe/segment"
    let voice = try XCTUnwrap(examples.first { $0["route"] as? String == path })
    let type = try XCTUnwrap(voice["contentType"] as? String)
    let bytes = try XCTUnwrap(Data(base64Encoded: try XCTUnwrap(voice["bodyBase64"] as? String)))
    func replacing(_ source: String, with replacement: String) throws -> Data {
      var copy = bytes
      let range = try XCTUnwrap(copy.range(of: Data(source.utf8)))
      copy.replaceSubrange(range, with: replacement.utf8)
      return copy
    }

    let observed = Mutex(0)
    let rejected = Mutex(0)
    let fixture = ChatHTTPFixture(
      onUnhandledRequest: { _ in rejected.withLock { $0 += 1 } },
      handler: { request in
        observed.withLock { $0 += 1 }
        return try ChatHTTPResponse(json: [
          "samples": FixtureVoiceSegment(request).audioByteCount / 2
        ])
      })
    var request = URLRequest(
      url: fixture.baseURL.appending(path: "api/voice-io/transcribe/segment"))
    request.httpMethod = "POST"
    let boundary = try XCTUnwrap(type.components(separatedBy: "boundary=").last)
    let extraOptions =
      "--" + boundary + "\r\nContent-Disposition: form-data; name=\"options\"\r\n\r\n"
      + #"{"previousTranscript":"","totalDurationSeconds":1}"# + "\r\n--" + boundary + "--"
    let longText = String(repeating: "x", count: 1_001)
    let invalid = try [
      ("application/json", bytes), (type, Data()), (type, bytes.dropLast(5)),
      (type, replacing("audio/wav", with: "text/plain")), (type, replacing("RIFF", with: "data")),
      (type, replacing("name=\"file\"", with: "name=\"another\"")),
      (type, replacing("name=\"editorContext\"", with: "name=\"options\"")),
      (type, replacing("--" + boundary + "--", with: extraOptions)),
      (type, replacing("previousTranscript", with: "unknown")),
      (type, replacing(#""previousTranscript":"""#, with: #""previousTranscript":"\#(longText)""#)),
      (type, replacing(#""before":"""#, with: #""before":"\#(longText)""#)),
      (type, replacing("selected", with: "unregistered")),
      (type, replacing(#""overlapDurationSeconds":0"#, with: #""overlapDurationSeconds":1"#)),
      (type, replacing(#""totalDurationSeconds":1"#, with: #""totalDurationSeconds":0"#)),
      (type, replacing(#""selected":"""#, with: #""selected":false"#))
    ]
    for (contentType, data) in invalid {
      request.setValue(contentType, forHTTPHeaderField: "Content-Type")
      request.httpBody = data
      do {
        _ = try await fixture.session.data(for: request)
        XCTFail("Invalid voice upload reached the handler")
      } catch let error as URLError { XCTAssertEqual(error.code, .unsupportedURL) }
    }
    XCTAssertEqual(rejected.withLock { $0 }, invalid.count)
    XCTAssertEqual(observed.withLock { $0 }, 0)
    request.setValue(type, forHTTPHeaderField: "Content-Type")
    request.httpBody = bytes
    let (data, _) = try await fixture.session.data(for: request)
    XCTAssertEqual(try JSONDecoder().decode([String: Int].self, from: data), ["samples": 1])
    XCTAssertEqual(observed.withLock { $0 }, 1)
  }
}
