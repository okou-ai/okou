import Foundation
import XCTest

@testable import Okou

@MainActor
final class ChatCardGapsTests: XCTestCase {
  func testZipReaderListsSafeEntriesExtractsContentAndRejectsTraversal() async throws {
    let tempURL = FileManager.default.temporaryDirectory
      .appendingPathComponent(UUID().uuidString)
      .appendingPathExtension("zip")
    let data = makeTestZip(entries: [
      ("docs/README.md", Data("# Hello".utf8)),
      ("../escape.txt", Data("bad".utf8)),
      ("__MACOSX/._README.md", Data("junk".utf8)),
      ("data/metrics.csv", Data("a,b\n1,2\n".utf8))
    ])
    try data.write(to: tempURL)
    defer { try? FileManager.default.removeItem(at: tempURL) }

    let archive = try await ArtifactZipReader.shared.readArchive(at: tempURL)
    XCTAssertEqual(archive.entries.map(\.path), ["data/metrics.csv", "docs/README.md"])
    let readme = try XCTUnwrap(archive.entries.first { $0.path == "docs/README.md" })
    XCTAssertTrue(readme.isPreviewable)
    let extracted = try await ArtifactZipReader.shared.extract(readme, from: archive)
    XCTAssertEqual(String(data: extracted, encoding: .utf8), "# Hello")
  }

  private func makeTestZip(entries: [(String, Data)]) -> Data {
    var output = Data()
    var central = Data()
    for (name, content) in entries {
      let nameData = Data(name.utf8)
      let localOffset = UInt32(output.count)
      let size = UInt32(content.count)
      appendUInt32(&output, 0x0403_4b50)
      appendUInt16(&output, 20)
      appendUInt16(&output, 0)
      appendUInt16(&output, 0)
      appendUInt16(&output, 0)
      appendUInt16(&output, 0)
      appendUInt32(&output, 0)
      appendUInt32(&output, size)
      appendUInt32(&output, size)
      appendUInt16(&output, UInt16(nameData.count))
      appendUInt16(&output, 0)
      output.append(nameData)
      output.append(content)
      appendUInt32(&central, 0x0201_4b50)
      appendUInt16(&central, 20)
      appendUInt16(&central, 20)
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt32(&central, 0)
      appendUInt32(&central, size)
      appendUInt32(&central, size)
      appendUInt16(&central, UInt16(nameData.count))
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt32(&central, 0)
      appendUInt32(&central, localOffset)
      central.append(nameData)
    }
    let centralOffset = UInt32(output.count)
    output.append(central)
    appendUInt32(&output, 0x0605_4b50)
    appendUInt16(&output, 0)
    appendUInt16(&output, 0)
    appendUInt16(&output, UInt16(entries.count))
    appendUInt16(&output, UInt16(entries.count))
    appendUInt32(&output, UInt32(central.count))
    appendUInt32(&output, centralOffset)
    appendUInt16(&output, 0)
    return output
  }

  private func appendUInt16(_ data: inout Data, _ value: UInt16) {
    data.append(UInt8(value & 0xff))
    data.append(UInt8((value >> 8) & 0xff))
  }

  private func appendUInt32(_ data: inout Data, _ value: UInt32) {
    data.append(UInt8(value & 0xff))
    data.append(UInt8((value >> 8) & 0xff))
    data.append(UInt8((value >> 16) & 0xff))
    data.append(UInt8((value >> 24) & 0xff))
  }
}
