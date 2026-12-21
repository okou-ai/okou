import CoreMedia
import Foundation
import Synchronization
import VideoToolbox

/// OKS2 sends one Annex B access unit per message. Decode off the UI actor,
/// in order, before the shared client acknowledges the frame to the host.
actor ComputerVideoDecoder {
  enum Failure: Error { case invalidFrame, unavailable }

  /// VideoToolbox owns the pixel storage. After the synchronous decode, this
  /// retained buffer is read only, including when AVKit presents it in PiP.
  struct Picture: @unchecked Sendable {
    let image: CVImageBuffer

    func sample() throws -> CMSampleBuffer {
      let time = CMClockGetTime(CMClockGetHostTimeClock())
      let timing = CMSampleTimingInfo(
        duration: .invalid, presentationTimeStamp: time, decodeTimeStamp: .invalid)
      let sample = try CMSampleBuffer(
        imageBuffer: image, formatDescription: CMVideoFormatDescription(imageBuffer: image),
        sampleTiming: timing)
      sample.sampleAttachments[0][.displayImmediately] = true
      return sample
    }
  }

  private var session: VTDecompressionSession?
  private var format: CMVideoFormatDescription?
  private var codec: Int?

  func decode(_ base64: String, codec: Int, key: Bool) throws -> Picture {
    try Task.checkCancellation()
    guard codec == 1 || codec == 2, self.codec == nil || self.codec == codec,
      base64.utf8.count <= 22_369_624, let data = Data(base64Encoded: base64),
      data.count <= 16 * 1024 * 1024
    else { throw Failure.invalidFrame }
    let unit = try AccessUnit(data: data, hevc: codec == 2)
    if key, !unit.parameters.isEmpty {
      let description = try unit.description(hevc: codec == 2)
      if description != format {
        let size = description.dimensions
        guard size.width > 0, size.width <= 3840, size.height > 0, size.height <= 2160
        else { throw Failure.invalidFrame }
        var decoder: VTDecompressionSession?
        let status = VTDecompressionSessionCreate(
          allocator: nil, formatDescription: description, decoderSpecification: nil,
          imageBufferAttributes: nil, outputCallback: nil, decompressionSessionOut: &decoder)
        guard status == noErr, let decoder else { throw Failure.unavailable }
        if let session { VTDecompressionSessionInvalidate(session) }
        self.session = decoder
        self.format = description
        self.codec = codec
      }
    }
    guard let session, let format else { throw Failure.invalidFrame }
    let sample = try unit.sample(format: format)
    let output = Mutex<Picture?>(nil)
    // Neither asynchronous decompression nor temporal reordering is enabled.
    let status = VTDecompressionSessionDecodeFrame(
      session, sampleBuffer: sample, flags: [], infoFlagsOut: nil,
      outputHandler: { result, _, image, _, _ in
        if result == noErr, let image {
          output.withLock { $0 = Picture(image: image) }
        }
      })
    guard status == noErr, let picture = output.withLock({ $0 }) else {
      throw Failure.unavailable
    }
    return picture
  }
}

extension ComputerVideoDecoder {
  private struct AccessUnit {
    private static let start = Data([0, 0, 1])
    private(set) var parameters: [Int: Data] = [:]
    private var bytes = Data()

    init(data: Data, hevc: Bool) throws {
      guard let first = data.range(of: Self.start), first.lowerBound <= 1,
        first.lowerBound == 0 || data[0] == 0
      else { throw Failure.invalidFrame }
      var offset = first.upperBound
      bytes.reserveCapacity(data.count)
      while offset < data.endIndex {
        let next = data.range(of: Self.start, in: offset..<data.endIndex)
        var end = next?.lowerBound ?? data.endIndex
        // A four-byte start code has a leading zero before the three-byte match.
        if next != nil, end > offset, data[end - 1] == 0 { end -= 1 }
        guard end - offset >= (hevc ? 2 : 1) else { throw Failure.invalidFrame }
        let type = hevc ? Int(data[offset] >> 1 & 63) : Int(data[offset] & 31)
        if hevc ? (32...34).contains(type) : (7...8).contains(type) {
          parameters[type] = data.subdata(in: offset..<end)
        } else {
          var size = UInt32(end - offset).bigEndian
          withUnsafeBytes(of: &size) { bytes.append(contentsOf: $0) }
          bytes.append(data[offset..<end])
        }
        guard let next else { break }
        offset = next.upperBound
      }
      guard !bytes.isEmpty else { throw Failure.invalidFrame }
    }

    func description(hevc: Bool) throws -> CMVideoFormatDescription {
      let sets = parameters.keys.sorted().compactMap { parameters[$0] }
      guard sets.count == (hevc ? 3 : 2) else { throw Failure.invalidFrame }
      if hevc { return try CMVideoFormatDescription(hevcParameterSets: sets) }
      return try CMVideoFormatDescription(h264ParameterSets: sets)
    }

    func sample(format: CMVideoFormatDescription) throws -> CMSampleBuffer {
      var block: CMBlockBuffer?
      var size = bytes.count
      let allocated = CMBlockBufferCreateWithMemoryBlock(
        allocator: nil, memoryBlock: nil, blockLength: size, blockAllocator: nil,
        customBlockSource: nil, offsetToData: 0, dataLength: size, flags: 0, blockBufferOut: &block)
      guard allocated == noErr, let block else { throw Failure.unavailable }
      let copied = bytes.withUnsafeBytes { raw -> OSStatus in
        guard let address = raw.baseAddress else { return -1 }
        return CMBlockBufferReplaceDataBytes(
          with: address, blockBuffer: block, offsetIntoDestination: 0, dataLength: size)
      }
      guard copied == noErr else { throw Failure.unavailable }
      var sample: CMSampleBuffer?
      var time = CMSampleTimingInfo(
        duration: .invalid, presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()),
        decodeTimeStamp: .invalid)
      let result = CMSampleBufferCreateReady(
        allocator: nil, dataBuffer: block, formatDescription: format, sampleCount: 1,
        sampleTimingEntryCount: 1, sampleTimingArray: &time, sampleSizeEntryCount: 1,
        sampleSizeArray: &size, sampleBufferOut: &sample)
      guard result == noErr, let sample else { throw Failure.invalidFrame }
      return sample
    }
  }
}
