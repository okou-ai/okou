import AVFoundation
import XCTest

@testable import Okou

@MainActor
final class ComputerVideoDecoderTests: XCTestCase {
  // Two 64x64 red frames encoded with x264 / x265, without B frames.
  func testDisplaysAVCAndHEVCKeyAndDeltaPictures() async throws {
    let avc =
      "AAAAAWdCwAraEJsBEAAAAwAQAAADAyjxImoAAAABaM4PyAAAAAFliIQ6EYoAAhjxwABA9jgACHlJyc"
      + "nXXXXXXXXXXXXg"
    let hevc =
      "AAAAAUABDAH//wFgAAADAJAAAAMAAAMAHroCQAAAAAFCAQEBYAAAAwCQAAADAAADAB6gIIEFlukpML"
      + "wFoCAAAAMAIAAAAwMhAAAAAUQBwHGBEgAAAAEoAa3gx6f/hqv/uuKXdbI+8v4="
    for (index, pair) in [[avc, "AAAAAUGaIDqCMA=="], [hevc, "AAAAAQIB0Al4gXyPzEA="]].enumerated() {
      let decoder = ComputerVideoDecoder()
      for (frame, data) in pair.enumerated() {
        let bytes = try XCTUnwrap(Data(base64Encoded: data))
        let picture = try await decoder.decode(bytes, codec: index + 1, key: frame == 0)
        let sample = try picture.sample()
        let image = try XCTUnwrap(sample.imageBuffer)
        XCTAssertEqual(CVPixelBufferGetWidth(image), 64)
        XCTAssertEqual(CVPixelBufferGetHeight(image), 64)
        XCTAssertTrue(sample.isValid)
        XCTAssertEqual(sample.sampleAttachments[0][.displayImmediately] as? Bool, true)
      }
    }
  }

  func testCannotDisplayDeltaFromAPreviousConnection() async throws {
    let decoder = ComputerVideoDecoder()
    do {
      let bytes = try XCTUnwrap(Data(base64Encoded: "AAAAAUGaIDqCMA=="))
      _ = try await decoder.decode(bytes, codec: 1, key: false)
      XCTFail("A new viewer must wait for its own key frame")
    } catch ComputerVideoDecoder.Failure.invalidFrame {}
  }
}
