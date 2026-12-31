import Foundation

public struct VoiceInputClient: Sendable {
  private let client: APIClient

  public init(client: APIClient) {
    self.client = client
  }

  struct VoiceReceipt: Decodable, Sendable {
    let offset: Int
    let fileId: String?
  }

  func uploadPackets(
    id: UUID, offset: Int, packets: [String], samples: Int? = nil, discard: Bool = false
  ) async throws -> VoiceReceipt {
    struct Patch: Encodable {
      let recordingId: UUID
      let offset: Int
      let packets: [String]
      let samples: Int?
      let discard: Bool
    }
    return try await client.request(
      "/api/uploads/voice", method: "PATCH",
      body: JSONEncoder().encode(
        Patch(recordingId: id, offset: offset, packets: packets, samples: samples, discard: discard)
      ))
  }

  func uploadClip(file: URL) async throws -> String {
    let clip = try await ChatAttachmentUpload(client: client).upload(
      file: file, filename: "Voice recording.wav", contentType: "audio/wav", requirePrivate: true
    ) { _ in }
    return clip.id
  }

}
