#if DEBUG || STAGING
  import AVFoundation
  import CCStateSwiftUI
  import Combine
  import SwiftUI

  /// Device checks in the isolated chat gallery. Use the real microphone by
  /// default. The two launch options replace only the hardware input boundary.
  @MainActor
  final class VoicePreviewInput: NSObject, VoiceInputEngine {
    static let enabled = ProcessInfo.processInfo.arguments.contains("--voice-preview")
    static let noFrames = ProcessInfo.processInfo.arguments.contains("--voice-no-frames")
    static let startFailure = ProcessInfo.processInfo.arguments.contains("--voice-start-failure")
    weak var engine: AVAudioEngine?

    func makeEngine() -> any VoiceInputEngine {
      if Self.noFrames || Self.startFailure { return self }
      let engine = AVAudioEngine()
      self.engine = engine
      return engine
    }

    func startInput(_ receive: @escaping @Sendable (AVAudioPCMBuffer) -> Void) throws {
      if Self.startFailure { throw NSError(domain: NSOSStatusErrorDomain, code: -50) }
    }

    func stopInput() {}
  }

  struct VoiceInputPreview: View {
    let input: VoicePreviewInput
    @ResolvedValue private var state: ComposerVoiceInputStore.Content?
    @State private var changes = 0
    @State private var failure: String?
    private let audio = AVAudioSession.sharedInstance()

    init(input: VoicePreviewInput, voice: ComposerVoiceInputStore) {
      self.input = input
      _state = ResolvedValue(voice.value)
    }

    var body: some View {
      VStack {
        let port = audio.currentRoute.outputs.first?.portType.rawValue ?? "–"
        let sources = (audio.availableInputs ?? []).map { $0.portType.rawValue }
        Text(verbatim: "Available inputs · " + sources.joined(separator: ", "))
        let duration = String(format: "%.2f", state?.duration ?? 0)
        Text(verbatim: "\(port) · \(Int(audio.sampleRate)) Hz · \(duration) s · changes \(changes)")
          .monospacedDigit()
        if let failure { Text(verbatim: failure) }
        if VoicePreviewInput.noFrames { Text(verbatim: "Simulated input without frames") }
        if VoicePreviewInput.startFailure { Text(verbatim: "Simulated start failure") }
        HStack {
          Button("Switch route") {
            do {
              let speaker = audio.currentRoute.outputs.first?.portType == .builtInSpeaker
              try audio.setCategory(
                .playAndRecord, mode: .measurement,
                options: speaker ? [.allowBluetoothHFP] : [.allowBluetoothHFP, .defaultToSpeaker])
              try audio.setPreferredSampleRate(audio.sampleRate == 48_000 ? 44_100 : 48_000)
            } catch { failure = error.localizedDescription }
          }
          Button("Simulate change") {
            if let engine = input.engine {
              NotificationCenter.default.post(
                name: .AVAudioEngineConfigurationChange, object: engine)
            }
          }
          Button("Interrupt") {
            NotificationCenter.default.post(
              name: AVAudioSession.interruptionNotification, object: audio,
              userInfo: [
                AVAudioSessionInterruptionTypeKey: AVAudioSession.InterruptionType.began.rawValue
              ])
          }
        }
        .disabled(state?.phase != .recording)
      }
      .font(.caption)
      .onReceive(
        NotificationCenter.default.publisher(for: .AVAudioEngineConfigurationChange)
          .receive(on: DispatchQueue.main)
      ) { note in
        if let engine = note.object as? AVAudioEngine, engine === input.engine { changes += 1 }
      }
    }
  }
#endif
