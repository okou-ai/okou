import AVFoundation
import Foundation

/// Owned by VoiceDraftSession. Keep a single encoder across all PATCHes so the
/// recording has one codec delay and no discontinuities at chunk boundaries.
final class VoiceOpusEncoder {
  static let batch = 250  // Five seconds of 20 ms packets.
  private let converter: AVAudioConverter
  private let format: AVAudioFormat
  private let output: AVAudioCompressedBuffer
  private var remainder = Data()
  private(set) var finished = false
  var packets: [String] = []
  var offset = 0

  init?() {
    guard
      let input = AVAudioFormat(
        commonFormat: .pcmFormatInt16, sampleRate: 16_000, channels: 1, interleaved: true),
      let opus = AVAudioFormat(settings: [
        AVFormatIDKey: kAudioFormatOpus, AVSampleRateKey: 16_000.0, AVNumberOfChannelsKey: 1,
        AVEncoderBitRateKey: 32_000
      ]),
      let converter = AVAudioConverter(from: input, to: opus)
    else { return nil }
    converter.bitRate = 32_000
    self.converter = converter
    format = input
    output = AVAudioCompressedBuffer(
      format: opus, packetCapacity: 1,
      maximumPacketSize: max(1275, converter.maximumOutputPacketSize))
  }

  func append(_ data: Data, final: Bool = false) throws {
    guard !finished else { return }
    remainder.append(data)
    // Cover encoder lookahead with silence. The final Ogg granule trims it.
    if final { remainder.append(Data(count: 640)) }
    var start = remainder.startIndex
    while remainder.endIndex - start >= 640 || (final && start < remainder.endIndex) {
      guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 320),
        let samples = buffer.int16ChannelData?.pointee
      else { throw VoiceDraftError.unavailable }
      let end = min(start + 640, remainder.endIndex)
      buffer.frameLength = 320
      let dest = UnsafeMutableRawBufferPointer(start: samples, count: 640)
      dest.initializeMemory(as: UInt8.self, repeating: 0)
      _ = remainder.copyBytes(to: dest, from: start..<end)
      try convert(buffer)
      start = end
    }
    remainder.removeSubrange(..<start)
    if final {
      try convert(nil)
      finished = true
    }
  }

  private func convert(_ input: AVAudioPCMBuffer?) throws {
    var supplied = false
    var status = AVAudioConverterOutputStatus.haveData
    while status == .haveData {
      var error: NSError?
      output.packetCount = 0
      output.byteLength = 0
      status = converter.convert(to: output, error: &error) { _, state in
        if let input, !supplied {
          supplied = true
          state.pointee = .haveData
          return input
        }
        state.pointee = input == nil ? .endOfStream : .noDataNow
        return nil
      }
      if let error { throw error }
      guard status != .error else { throw VoiceDraftError.unavailable }
      if output.packetCount == 1 {
        packets.append(
          Data(bytes: output.data, count: Int(output.byteLength)).base64EncodedString())
      }
    }
  }
}
