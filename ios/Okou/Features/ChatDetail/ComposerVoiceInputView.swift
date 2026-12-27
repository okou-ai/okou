import CCStateSwiftUI
import SwiftUI
import UIKit

/// A plain toolbar action like the composer's add button, with a spinner while the recorder starts.
/// It is placed under the composer's `StoreProvider`.
struct ComposerVoiceInputButton: View {
  let voice: ComposerVoiceInputStore
  /// The composer starts input once the reader has allowed sharing with AI services.
  let start: @MainActor () -> Void
  @ResolvedValue private var phase: ComposerVoiceInputStore.Phase?

  init(voice: ComposerVoiceInputStore, start: @escaping @MainActor () -> Void) {
    self.voice = voice
    self.start = start
    _phase = ResolvedValue(voice.phaseValue)
  }

  var body: some View {
    Button {
      start()
    } label: {
      Group {
        if phase == .starting {
          ProgressView().controlSize(.small).tint(OkouColor.mutedForeground)
        } else {
          OkouToolbarIcon("mic")
        }
      }
      .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
      .contentShape(Circle())
    }
    .okouPlainButtonStyle(.circle)
    .accessibilityLabel("Voice input")
    .accessibilityIdentifier("voice-input")
    .disabled(phase != .idle)
  }
}

/// Permission and capture failures stay visible in the existing composer notice area.
struct ComposerVoiceInputNotice: View {
  let voice: ComposerVoiceInputStore
  @ResolvedValue private var recording: ComposerVoiceInputStore.Content?
  @Environment(\.openURL) private var openURL

  init(voice: ComposerVoiceInputStore) {
    self.voice = voice
    _recording = ResolvedValue(voice.value)
  }

  var body: some View {
    if let error = recording?.error {
      OkouBanner(Text(error), icon: "mic", tone: .problem) {
        if recording?.microphoneDenied == true {
          Button("Open Settings") {
            if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
          }
        }
      }
      .accessibilityIdentifier("voice-input-status")
    }
  }
}

struct ComposerVoiceInputTray: View {
  let voice: ComposerVoiceInputStore
  let canSend: Bool
  let send: @MainActor () async -> Void
  /// Sending or transcribing uploads the recording, so it waits for the reader's permission.
  let requireSharing: @MainActor (@escaping @MainActor () -> Void) -> Void
  @ResolvedValue private var recording: ComposerVoiceInputStore.Content?
  @State private var lastSampleAt = Date.distantPast
  @State private var sampleInterval = OkouMotion.waveformSample

  init(
    voice: ComposerVoiceInputStore, canSend: Bool,
    send: @escaping @MainActor () async -> Void,
    requireSharing: @escaping @MainActor (@escaping @MainActor () -> Void) -> Void
  ) {
    self.voice = voice
    self.canSend = canSend
    self.send = send
    self.requireSharing = requireSharing
    _recording = ResolvedValue(voice.value)
  }

  private var state: ComposerVoiceInputStore.Content { recording ?? voice.snapshot }

  var body: some View {
    HStack(spacing: OkouSpace.xs) {
      Button {
        Task { await voice.discard() }
      } label: {
        OkouToolbarIcon("x")
          .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
          .contentShape(Rectangle())
      }
      .okouPlainButtonStyle(.circle)
      .accessibilityLabel("Discard recording")
      .disabled(state.phase == .processing)

      Group {
        if state.phase == .recording || state.audioUpload != nil {
          OkouLiveWaveform(
            levels: state.levels, lastSampleAt: lastSampleAt, interval: sampleInterval,
            isLive: state.phase == .recording)
        } else if state.phase == .processing {
          HStack(spacing: OkouSpace.sm) {
            ProgressView().controlSize(.small).tint(OkouColor.mutedForeground)
            Text("Preparing text…")
          }
        } else if state.phase == .saved {
          Text("Recording saved")
        }
      }
      .font(.okou(.subheadline))
      .foregroundStyle(OkouColor.mutedForeground)
      .frame(maxWidth: .infinity, alignment: .leading)
      .frame(height: OkouControl.waveformHeight)

      if state.audioUpload != nil {
        ProgressView()
          .controlSize(.small)
          .tint(OkouColor.mutedForeground)
          .accessibilityLabel("Uploading recording…")
          .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
          // Reserve the transcription button's space so the spinner replaces the send arrow.
          .padding(.trailing, state.voiceOnly ? 0 : OkouControl.minimumTarget + OkouSpace.xs)
      } else if state.phase == .recording || state.phase == .saved {
        if state.canSendAudio {
          Button {
            requireSharing { Task { await voice.finish(asAudio: true, send: send) } }
          } label: {
            OkouToolbarIcon("arrow-up")
          }
          .buttonStyle(.borderedProminent)
          .buttonBorderShape(.circle)
          .tint(OkouColor.primary)
          .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
          .accessibilityLabel("Send recording")
          .disabled(!canSend || !state.canUseRecording)
        }

        if !state.voiceOnly {
          Button {
            requireSharing { Task { await voice.finish(asAudio: false) } }
          } label: {
            OkouToolbarIcon("check")
          }
          .buttonStyle(.bordered)
          .buttonBorderShape(.circle)
          .tint(OkouColor.foreground)
          .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
          .accessibilityLabel("Transcribe recording")
          .accessibilityIdentifier("finish-voice-input")
          .disabled(!state.canUseRecording)
        }
      }
    }
    .frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget)
    .accessibilityIdentifier("voice-input-tray")
    .sensoryFeedback(.start, trigger: state.phase == .recording)
    .onChange(of: state.levels) { _, _ in
      let now = Date.now
      let gap = now.timeIntervalSince(lastSampleAt)
      if gap > 0.01 && gap < 0.5 { sampleInterval = sampleInterval * 0.7 + gap * 0.3 }
      lastSampleAt = now
    }
  }
}

/// Animates a container whose layout follows the voice tray. The phase is read from the session
/// graph, so the container changes in the same transaction as the composer.
struct ComposerVoiceAnimation: ViewModifier {
  let animation: Animation?
  @ResolvedValue private var phase: ComposerVoiceInputStore.Phase?

  init(voice: ComposerVoiceInputStore?, animation: Animation?) {
    self.animation = animation
    _phase = ResolvedValue(voice?.phaseValue ?? ComposerVoiceInputStore.idlePhase)
  }

  func body(content: Content) -> some View {
    content.animation(animation, value: phase)
  }
}
