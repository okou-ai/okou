import CCStateSwiftUI
import ChatData
import ChatDomain
import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// The draft, its uploads and its voice input are read from the composer's CCState graph.
struct ChatComposerView: View {
  let isBusy: Bool
  let showsProgress: Bool
  let canStop: Bool
  let needsUpgrade: Bool
  let error: String?
  let attachmentURL: URL
  let draftState: ComposerDraftStore
  let submit: @MainActor () async -> Void
  let refresh: (@MainActor () async -> Void)?

  var dismissError: (@MainActor () -> Void)?
  var stopRun: (@MainActor () async -> Void)?
  var modelSelection: ChatModelSelectionStore?
  var connectorSelection: ComposerConnectorStore?
  var mentionSource: ComposerMentionSource?
  var workflowSource: ComposerWorkflowSource?

  var sendTransition: ConversationSendTransition?
  /// A For you card owns its expanded input and decides whether to fold it away when the
  /// keyboard closes. Its own files are context, and the page sets the input's width.
  var directionKeyboardDismissed: (() -> Void)?
  var placeholder = ""
  /// A new chat offers its tasks above an empty composer, and their templates once one is chosen.
  var offersTasks = false
  var recommendedFollowup: String?
  var showsTrailingFeedbackInput = false
  var project: ChatProject?
  var removeProject: (() -> Void)?

  /// The workspace root provides the session Store that keeps the composer's graph.
  var body: some View { ChatComposerContent(configuration: self) }
}

private struct ChatComposerContent: View {
  let configuration: ChatComposerView
  @ResolvedValue private var draftPresentation: ComposerDraftPresentation?
  @ResolvedValue private var resolvedModels: ChatModelSelectionStore.Presentation??
  /// The connector choices' writes, which gate sending, kept in the session Store.
  @ResolvedValue private var resolvedConnectors: ComposerConnectorStore.Status?

  init(configuration: ChatComposerView) {
    self.configuration = configuration
    _draftPresentation = ResolvedValue(configuration.draftState.presentation)
    _resolvedModels = ResolvedValue(
      ChatModelSelectionStore.presentation(of: configuration.modelSelection))
    _resolvedConnectors = ResolvedValue(
      ComposerConnectorStore.status(
        of: configuration.connectorSelection ?? configuration.modelSelection?.connectors))
  }

  private var isBusy: Bool { configuration.isBusy }
  private var showsProgress: Bool { configuration.showsProgress }
  private var canStop: Bool { configuration.canStop }
  private var needsUpgrade: Bool { configuration.needsUpgrade }
  private var error: String? { configuration.error }
  private var attachmentURL: URL { configuration.attachmentURL }
  private var draftState: ComposerDraftStore { configuration.draftState }
  private var attachments: AttachmentDraftStore { configuration.draftState.attachments }
  private var submit: @MainActor () async -> Void { configuration.submit }
  private var refresh: (@MainActor () async -> Void)? { configuration.refresh }
  private var modelSelection: ChatModelSelectionStore? { configuration.modelSelection }
  private var connectorSelection: ComposerConnectorStore? { configuration.connectorSelection }
  private var mentionSource: ComposerMentionSource? { configuration.mentionSource }
  private var workflowSource: ComposerWorkflowSource? { configuration.workflowSource }
  private var sendTransition: ConversationSendTransition? { configuration.sendTransition }
  private var writesDirection: Bool { configuration.directionKeyboardDismissed != nil }
  private var showsTrailingFeedbackInput: Bool { configuration.showsTrailingFeedbackInput }
  private var project: ChatProject? { configuration.project }
  private var removeProject: (() -> Void)? { configuration.removeProject }
  /// This render's graph value. The synchronous read only covers a missing first resolution.
  private var current: ComposerDraftPresentation {
    draftPresentation ?? draftState.currentPresentation
  }
  /// The model selection's graph value for this render, with the same fallback.
  private var models: ChatModelSelectionStore.Presentation? {
    resolvedModels ?? modelSelection?.presentation
  }
  private var composerComputers: RemoteDeviceResources? {
    guard models?.isClosed == false else { return nil }
    return connectorSelection?.remoteDevices
  }
  /// The connector choices' graph value for this render, with the same fallback.
  private var connectors: ComposerConnectorStore.Status {
    resolvedConnectors
      ?? (connectorSelection ?? modelSelection?.connectors)?.status
      ?? ComposerConnectorStore.Status()
  }
  /// The model selection's part of send admission; a composer without one is not gated.
  private var modelsAllowSending: Bool {
    guard modelSelection != nil, let models else { return true }
    return models.canSend && connectors.canSend
  }

  @State private var isFocused = false
  @State private var showsPhotos = false
  @State private var sharedFiles: [URL] = []
  @State private var showsFiles = false
  @State private var showsConnectors = false
  @State private var showsComputers = false
  @State private var showsModels = false
  @State private var selectedPhotos: [PhotosPickerItem] = []
  @State private var showsCamera = false
  @State private var showsAddSheet = false
  /// What "Add to chat" asked for; the composer opens it once the sheet has gone.
  @State private var pendingAdd: ComposerAddAction?
  @State private var templateSheet: ComposerTemplateSheet.Start?
  @State private var showsTemplate = false
  /// The kind "Change template" asked for; its library opens once the template has closed.
  @State private var pendingTemplates: ChatCreationOptions.Mode?
  /// A chosen template the workspace no longer has. The message waits until it is replaced.
  @State private var unavailableTemplate: MessageJSON?
  @State private var showsScanner = false
  @State private var sendFeedback = 0
  @State private var stopFeedback = 0
  @State private var mountedVoice: ComposerVoiceInputStore?
  @Environment(\.scenePhase) private var scenePhase
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.newChatActivation) private var newChatActivation
  @Environment(\.workspaceChatPresentation) private var presentation
  @Environment(\.composerTemplates) private var templates
  /// Sent text and voice reach third-party AI services, so the account allows that once first.
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  private let actionSize = OkouControl.minimumTarget

  private var hasText: Bool {
    !current.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
  }
  private var hasContent: Bool { hasContent(in: current) }
  private func hasContent(in value: ComposerDraftPresentation) -> Bool {
    guard writesDirection else { return value.hasContent }
    return !value.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
      || !value.voiceClipIDs.isEmpty
      || value.draft.document.parts.contains {
        $0["type"]?.string != "text" && ComposerAttributedDocument.isInline($0)
      }
  }
  private func canPerformAction(on value: ComposerDraftPresentation) -> Bool {
    !isBusy && !needsUpgrade && !value.draft.closed && value.attachments.isReady && value.canSend
      && !value.draft.document.templates.contains { $0 == unavailableTemplate }
  }
  /// The rollout hides every way to start from a template. One the draft already holds, such as
  /// from the web, keeps its card, or it would be sent unseen.
  private var offersTemplates: Bool {
    templates != nil && models?.isClosed == false
      && models?.snapshot.switches?.isEnabled("iosComposerTemplates") == true
  }
  /// A task chosen before the rollout ended has no chip left to remove it.
  private var withdrawsTask: Bool {
    models?.snapshot.switches != nil && !offersTemplates && current.draft.creation.mode != nil
  }
  private var mode: ChatCreationOptions.Mode? {
    offersTemplates ? current.draft.creation.mode : nil
  }
  /// Tasks are offered while the composer is untouched and leave with the first word.
  private var offersTasks: Bool {
    configuration.offersTasks && offersTemplates && mode == nil && current.text.isEmpty
      && !current.hasContent && !voiceActive && !isBusy && !needsUpgrade
  }
  private var canPerformPrimaryAction: Bool {
    canPerformAction(on: current) && (showsStop || (hasContent && modelsAllowSending))
  }
  private var showsEditingLayout: Bool {
    isFocused || current.draft.focusRequest != nil
      || presentation?.keepsComposerExpanded == true
  }
  private var focusAnimation: Animation? {
    guard !reduceMotion, presentation?.isTransitioning != true,
      presentation?.allowsFocus != false
    else { return nil }
    return sendTransition?.composerAnimation ?? .easeInOut(duration: 0.22)
  }
  /// The tasks, the tray and the card unfold with the greeting above them.
  private var taskAnimation: Animation? {
    guard focusAnimation != nil else { return nil }
    return sendTransition?.composerAnimation ?? OkouMotion.disclosure
  }
  /// A draft keeps the open layout after the keyboard closes; collapsing it cut the text to
  /// one truncated line under the controls. Voice input opens it too, and the model sheet
  /// keeps it open while the keyboard is down under the sheet.
  private var expandsInput: Bool {
    if voiceActive { return hasContent && !current.containsOnlyFinishingRecording }
    return writesDirection || showsEditingLayout || hasText || mode != nil
      || current.draft.document.hasFeedback || showsModels
  }
  private var presentsTool: Bool {
    showsAddSheet || pendingAdd != nil || showsModels || showsConnectors || showsComputers
      || showsPhotos || showsFiles || showsCamera || showsScanner || templateSheet != nil
      || showsTemplate || pendingTemplates != nil
  }
  private var showsStop: Bool { canStop && !hasContent }
  private var voiceActive: Bool {
    guard let phase = current.voicePhase else { return false }
    return phase == .recording || phase == .processing || phase == .saved
  }
  private var retainsInputWithoutKeyboard: Bool {
    presentsTool || (current.voicePhase ?? .idle) != .idle
  }
  private var visibleFollowup: String? {
    guard !canStop, !voiceActive, current.text.isEmpty, !hasContent,
      !isBusy, !needsUpgrade,
      current.canSend, let followup = configuration.recommendedFollowup,
      !followup.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    else { return nil }
    return followup
  }

  private func dismissNotice() {
    draftState.dismissWriteNotice()
    if error != nil { configuration.dismissError?() }
  }

  var body: some View {
    ChatComposerLayout(isExpanded: showsEditingLayout, isInset: !writesDirection) {
      composerNotices
    } input: {
      composerInput
    }
    .animation(focusAnimation, value: isFocused)
    .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: voiceActive)
    .animation(taskAnimation, value: mode)
    .animation(taskAnimation, value: offersTasks)
    .animation(taskAnimation, value: current.draft.document.templates)
    .background {
      // A picker or active voice input can hide the keyboard. Only the uncovered direction editor
      // owns dismissal, and only after an interactive hide has actually finished.
      if let didDismiss = configuration.directionKeyboardDismissed, !retainsInputWithoutKeyboard {
        Color.clear.onReceive(
          NotificationCenter.default.publisher(for: UIResponder.keyboardDidHideNotification)
        ) { notification in
          guard scenePhase == .active,
            notification.userInfo?[UIResponder.keyboardIsLocalUserInfoKey] as? Bool != false
          else { return }
          didDismiss()
        }
      }
    }
    .sensoryFeedback(.impact(weight: .light), trigger: sendFeedback)
    .sensoryFeedback(.impact(weight: .medium), trigger: stopFeedback)
    .sensoryFeedback(.error, trigger: error) { _, new in new != nil }
    .onChange(of: connectorSelection.map(ObjectIdentifier.init), initial: true) { _, _ in
      showsConnectors = false
    }
    .onChange(of: withdrawsTask, initial: true) { _, withdraws in
      if withdraws { draftState.setCreation(ChatCreationOptions()) }
    }
    .onChange(of: composerComputers.map(ObjectIdentifier.init)) { _, _ in
      if pendingAdd == .computers { pendingAdd = nil }
      showsComputers = false
    }
    .sheet(isPresented: $showsAddSheet, onDismiss: openPendingAdd) {
      ComposerAddSheet(
        attachments: attachments, connectorSelection: connectorSelection,
        canOpenComputers: composerComputers != nil,
        offersTemplates: offersTemplates && !writesDirection && !needsUpgrade,
        clearDraft: clearDraftAction
      ) { action in
        pendingAdd = action
        showsAddSheet = false
      }
    }
    .sheet(item: $templateSheet) { start in
      if let templates {
        ComposerTemplateSheet(
          start: start, draft: draftState, source: templates, close: closeTemplateSheet)
      }
    }
    .fullScreenCover(isPresented: $showsTemplate, onDismiss: openPendingTemplates) {
      if let templates {
        ComposerTemplatePreview(
          draft: draftState, source: templates, used: closeTemplate, change: changeTemplate)
      }
    }
    .sheet(isPresented: $showsModels) {
      if let modelSelection { ChatModelPickerView(selection: modelSelection) }
    }
    .sheet(isPresented: $showsConnectors) {
      if let connectorSelection {
        ComposerConnectorSheet(store: connectorSelection)
          .presentationDetents([.medium, .large])
          .presentationDragIndicator(.visible)
          .okouSheetBackground()
      }
    }
    .sheet(isPresented: $showsComputers) {
      if let resources = composerComputers {
        NavigationStack {
          ComputersView(resources: resources, close: { showsComputers = false })
        }
        .presentationDragIndicator(.visible)
        .okouSheetBackground()
        .onChange(of: resources.viewer.floating?.id) { _, id in
          if id != nil { showsComputers = false }
        }
      }
    }
    // Model settings decide whether the draft can be sent, so a mounted composer loads them
    // while the reader types; the open composer's model control shows what they resolve to.
    .task(id: modelSelection.map { ObjectIdentifier($0) }) {
      await modelSelection?.open()
    }
    .onChange(
      of: [workflowSource?.id.uuidString, mentionSource?.skillProjectID], initial: true
    ) { _, _ in
      draftState.editor.workflows.configure(
        source: workflowSource, projectID: mentionSource?.skillProjectID)
    }
    .onChange(of: ObjectIdentifier(draftState), initial: true) { _, _ in
      mountedVoice?.suspend()
      mountedVoice = draftState.voice
    }
    .task(id: scenePhase) {
      guard scenePhase == .active else { return }
      do {
        let files = try await ShareInbox.pendingFiles()
        guard !Task.isCancelled else { return }
        sharedFiles = files
      } catch {
        guard !Task.isCancelled else { return }
        attachments.error = error.localizedDescription
      }
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .background { mountedVoice?.suspend() }
    }
    .onChange(of: newChatActivation) { _, _ in
      pendingAdd = nil
      showsAddSheet = false
      showsConnectors = false
      showsComputers = false
      showsModels = false
      showsCamera = false
      showsScanner = false
      showsPhotos = false
      showsFiles = false
      templateSheet = nil
      pendingTemplates = nil
      showsTemplate = false
    }
    .onDisappear {
      draftState.editor.workflows.dismiss()
      mountedVoice?.suspend()
    }
    .fullScreenCover(isPresented: $showsCamera) {
      ComposerCamera { url in attachments.importFiles([url]) }
        .ignoresSafeArea()
    }
    .fullScreenCover(isPresented: $showsScanner) {
      ComposerDocumentScanner { url in attachments.importFiles([url]) }
        .ignoresSafeArea()
    }
    .photosPicker(
      isPresented: $showsPhotos, selection: $selectedPhotos,
      matching: .any(of: [.images, .videos]), preferredItemEncoding: .current
    )
    .onChange(of: selectedPhotos) { _, photos in
      guard !photos.isEmpty else { return }
      attachments.importPhotos(photos)
      selectedPhotos = []
    }
    .fileImporter(
      isPresented: $showsFiles, allowedContentTypes: [.item], allowsMultipleSelection: true
    ) {
      switch $0 {
      case .success(let urls): attachments.importFiles(urls)
      case .failure(let error): attachments.report(error)
      }
    }
  }

  private func textInput(id inputID: UUID, followup: String?) -> some View {
    ChatFeedbackComposer(
      state: draftState, presentation: current, inputID: inputID,
      isFocused: $isFocused,
      acceptsImages: !isBusy && !needsUpgrade && !voiceActive,
      placeholder: mode?.placeholder ?? configuration.placeholder,
      followup: followup,
      showsTrailingParagraph: showsTrailingFeedbackInput,
      expanded: showsEditingLayout || mode != nil,
      mentionSource: mentionSource,
      sendFromKeyboard: writesDirection ? nil : sendDraft
    )
    .id(inputID)
    .transition(.identity)
    .disabled(!current.draft.document.isSupported)
  }

  private var canSendRecording: Bool {
    !isBusy && !needsUpgrade && current.attachments.isReady && modelsAllowSending
      && draftState.canEditVoice
  }

  private var addButton: some View {
    let uncertain = connectorSelection != nil && connectors.uncertain
    return Button {
      showsAddSheet = true
    } label: {
      OkouToolbarIcon("plus")
        .frame(width: actionSize, height: actionSize)
        .contentShape(Rectangle())
        .overlay(alignment: .topTrailing) {
          if uncertain {
            OkouIcon("circle-alert", size: OkouIconSize.badge)
              .foregroundStyle(OkouStatusColor.warning)
          }
        }
    }
    .okouPlainButtonStyle(.circle)
    .accessibilityLabel("Add attachments and tools")
    .accessibilityValue(uncertain ? "Confirm connector settings before sending" : "")
    .disabled(isBusy || needsUpgrade)
  }

  /// The chosen task beside `+`: its settings and the way out are each one tap away.
  @ViewBuilder
  private var taskChip: some View {
    if let mode {
      OkouChosenTaskChip(
        title: Text(mode.label), icon: mode.symbol, removeLabel: Text(mode.removeTitle),
        action: openTaskSettings, remove: removeTask
      )
      .accessibilityElement(children: .contain)
      .accessibilityIdentifier("composer-task")
      .disabled(isBusy || needsUpgrade)
      .transition(reduceMotion ? .identity : .opacity)
    }
  }

  private var trailingActions: some View {
    HStack(spacing: OkouSpace.xs) {
      if expandsInput, let modelSelection {
        ChatModelPickerButton(selection: modelSelection, action: { showsModels = true })
          .disabled(needsUpgrade)
          .frame(width: actionSize, height: actionSize)
      }
      if current.showsMicrophone, let voice = draftState.voice {
        voiceInput(voice)
      }
      ChatComposerPrimaryAction(
        showsProgress: showsProgress,
        showsStop: showsStop,
        hasContent: hasContent,
        canPerformPrimaryAction: canPerformPrimaryAction,
        actionSize: actionSize,
        reduceMotion: reduceMotion,
        performPrimary: performPrimaryAction
      )
      .frame(width: actionSize, height: actionSize)
    }
  }

  private func voiceInput(_ voice: ComposerVoiceInputStore) -> some View {
    ComposerVoiceInputButton(voice: voice) {
      requireAIDataSharing { Task { await voice.start() } }
    }
    .disabled(isBusy || needsUpgrade || voiceActive || !current.canEditVoice)
  }

  private func stopRun() async {
    if let stop = configuration.stopRun {
      await stop()
    } else {
      await submit()
    }
  }

  private func performPrimaryAction() {
    guard canPerformPrimaryAction else { return }
    if showsStop {
      Task {
        stopFeedback += 1
        await stopRun()
      }
    } else {
      sendDraft()
    }
  }

  // A hardware Return can follow an edit before SwiftUI renders the updated draft.
  private func canSendDraft(_ value: ComposerDraftPresentation) -> Bool {
    canPerformAction(on: value) && hasContent(in: value) && modelSelection?.canSend != false
  }

  private func sendDraft() {
    let value = draftState.currentPresentation
    guard canSendDraft(value) else { return }
    let generation = value.draft.generation
    Task {
      guard await requireAIDataSharing.allows(), !Task.isCancelled else { return }
      let latest = draftState.currentPresentation
      guard latest.draft.generation == generation, canSendDraft(latest) else { return }
      sendFeedback += 1
      await submit()
    }
  }

  /// "Clear draft" in Add to chat, only while there is something to clear.
  private var clearDraftAction: (() -> Void)? {
    guard current.hasContent || current.error != nil else { return nil }
    let state = draftState
    return { state.clear() }
  }

  private func closeTemplateSheet() { templateSheet = nil }

  private func closeTemplate() { showsTemplate = false }

  private func changeTemplate(_ kind: ChatCreationOptions.Mode) {
    pendingTemplates = kind
    showsTemplate = false
  }

  private func openPendingTemplates() {
    guard let kind = pendingTemplates else { return }
    pendingTemplates = nil
    templateSheet = .library(kind)
  }

  private func openPendingAdd() {
    guard let action = pendingAdd else { return }
    pendingAdd = nil
    switch action {
    case .camera: showsCamera = true
    case .photos: showsPhotos = true
    case .scan: showsScanner = true
    case .files: showsFiles = true
    case .connectors: showsConnectors = true
    case .computers: showsComputers = composerComputers != nil
    case .templates: templateSheet = .library(mode ?? .presentation)
    }
  }
}

private struct ComposerVoiceDraftChip: View {
  let fileIDs: [String]
  let playback: VoiceClipPlayback
  let isDisabled: Bool
  let onRemove: () -> Void

  var body: some View {
    OkouAttachmentCard {
      HStack(spacing: OkouSpace.xs) {
        MessageVoicePlayer(
          fileIDs: fileIDs, style: .composer, playback: playback,
          identifier: "composer-voice-player"
        )
        .id(fileIDs)
        OkouAttachmentRemoveButton(
          name: "voice draft",
          accessibilityLabelOverride: String(localized: "Remove voice draft"),
          action: onRemove
        )
        .disabled(isDisabled)
        .accessibilityIdentifier("remove-composer-voice-draft")
      }
    }
  }
}

private struct ComposerProjectChip: View {
  let project: ChatProject
  let removeProject: (() -> Void)?

  var body: some View {
    OkouAttachmentCard {
      HStack(spacing: OkouSpace.xs) {
        OkouComposerItemLabel(title: Text(verbatim: project.name)) {
          OkouIcon("folder", size: OkouIconSize.inline)
            .foregroundStyle(OkouColor.mutedForeground)
        }
        .frame(maxWidth: OkouControl.composerItemMaxWidth, alignment: .leading)
        if let removeProject {
          OkouAttachmentRemoveButton(name: project.name, action: removeProject)
        }
      }
    }
    .accessibilityElement(children: .contain)
    .accessibilityLabel("Project: \(project.name)")
  }
}

extension ChatComposerContent {
  fileprivate var composerNotices: some View {
    Group {
      writeNotice
      let contextLabels = ChatDraftDocument(
        parts: current.draft.document.parts.filter {
          !ComposerAttributedDocument.isInline($0) && !ChatDraftDocument.isTemplate($0)
        }
      ).contextLabels
      if !contextLabels.isEmpty {
        Text(contextLabels.joined(separator: " · "))
          .font(.okou(.footnote)).foregroundStyle(OkouColor.mutedForeground).lineLimit(3)
          .padding(.horizontal, OkouSpace.md)
          .accessibilityLabel("Saved context: " + contextLabels.joined(separator: ", "))
      }
      SharedAttachmentBanner(sharedFiles: $sharedFiles, attachments: attachments)
        .disabled(isBusy || needsUpgrade || voiceActive || !current.draft.document.isSupported)
      let chosen = templates == nil ? [] : current.draft.document.templates
      let hasComposerItems =
        project != nil || !current.voiceClipIDs.isEmpty || current.attachments.hasAttachments
        || !chosen.isEmpty
      if hasComposerItems {
        ChatAttachmentChips(
          draft: attachments, content: current.attachments, isDisabled: isBusy || needsUpgrade
        ) {
          if let project {
            ComposerProjectChip(project: project, removeProject: removeProject)
              .disabled(isBusy || needsUpgrade)
          }
          if !current.voiceClipIDs.isEmpty {
            ComposerVoiceDraftChip(
              fileIDs: current.voiceClipIDs,
              playback: draftState.voicePlayback,
              isDisabled: isBusy || needsUpgrade || voiceActive,
              onRemove: { draftState.removeVoiceClips() })
          }
          if let templates {
            ForEach(Array(chosen.enumerated()), id: \.offset) { _, part in
              templateCard(part, source: templates)
            }
          }
        }
      }
      taskOffer
    }
    .chatFeedbackContentAnchor()
  }

  @ViewBuilder
  private var writeNotice: some View {
    switch current.notice(deliveryError: error) {
    case .unsupported:
      OkouBanner(
        Text("This draft contains content this app cannot edit. Open it on the web."),
        icon: "file-warning", tone: .problem
      ) {
        Link("Open on web", destination: attachmentURL)
      }
    case .draft(let message):
      OkouBanner(Text(message), icon: "circle-alert", tone: .problem) {
        if current.status.conflictingRemote != nil {
          Button("Keep this draft") { draftState.keepLocal() }
          Button("Use other device's draft") { draftState.useRemote() }
        } else if current.hasLocalFailure {
          Button("Copy draft text") { UIPasteboard.general.string = draftState.text }
            .disabled(current.text.isEmpty)
          Button("Save on this device") { draftState.retryLocalSave() }
            .disabled(!current.canRetryLocalSave)
        } else {
          Button("Retry draft sync") { Task { await draftState.synchronize() } }
        }
      }
    case .voice:
      if let voice = draftState.voice {
        ComposerVoiceInputNotice(voice: voice, dismiss: dismissNotice)
      }
    case .delivery(let message):
      OkouBanner(Text(message), icon: "circle-alert", tone: .problem, dismiss: dismissNotice) {
        if let refresh {
          Button("Refresh") { Task { await refresh() } }
          Link("Open on web", destination: attachmentURL)
        }
      }
    case .attachment(let message):
      OkouBanner(Text(message), icon: "paperclip", tone: .problem, dismiss: dismissNotice)
    case .sync(let warning):
      OkouBanner(Text(warning), icon: "refresh-cw", dismiss: dismissNotice) {
        Button("Sync draft") { Task { await draftState.synchronize() } }
      }
    case nil:
      EmptyView()
    }
  }

  private func openTaskSettings() { templateSheet = .settings }

  /// The task leaves with its template; what was written stays.
  private func removeTask() { draftState.choose(nil) }

  private func showTemplates(_ mode: ChatCreationOptions.Mode) { templateSheet = .library(mode) }

  private func templateCard(_ part: MessageJSON, source: ComposerTemplateSource) -> some View {
    ComposerTemplateCard(
      source: source, part: part, isDisabled: isBusy || needsUpgrade,
      open: offersTemplates ? { showsTemplate = true } : nil,
      remove: { draftState.removeTemplate(keepingTask: configuration.offersTasks) },
      availabilityChanged: { isAvailable in
        if isAvailable {
          if unavailableTemplate == part { unavailableTemplate = nil }
        } else {
          unavailableTemplate = part
        }
      })
  }

  /// The tasks of a new chat, or the templates of the one that was chosen.
  @ViewBuilder
  private var taskOffer: some View {
    if offersTasks {
      OkouChipRail(inset: OkouControl.pageInset) {
        ForEach([ChatCreationOptions.Mode.presentation, .website, .image], id: \.self) { mode in
          OkouTaskChip(title: Text(mode.label), icon: mode.symbol) { draftState.choose(mode) }
            .accessibilityIdentifier("task-\(mode.rawValue)")
        }
      }
      .padding(.horizontal, -OkouControl.pageInset)
      .transition(reduceMotion ? .identity : .opacity)
    } else if configuration.offersTasks, let templates, let mode,
      current.draft.document.templates.isEmpty
    {
      ComposerTemplateTray(
        source: templates, mode: mode, isDisabled: isBusy || needsUpgrade,
        choose: { draftState.choose($0) },
        showAll: { showTemplates(mode) }
      )
      .transition(reduceMotion ? .identity : .opacity)
    }
  }

  fileprivate var composerInput: some View {
    let inputID = current.attachments.inputID
    return VStack(alignment: .trailing, spacing: 0) {
      // Retired native editors must leave immediately. Fading a first responder
      // through a draft reset can restart keyboard avoidance during the send flight.
      let followup = visibleFollowup
      let hidesEditor = voiceActive && !expandsInput
      OkouComposerSurface(
        isExpanded: expandsInput,
        compactTrailingCount: current.showsMicrophone ? 2 : 1,
        showsBottomBar: voiceActive,
        hasInlineTarget: showsEditingLayout && followup != nil
      ) {
        textInput(id: inputID, followup: followup)
          .frame(height: hidesEditor ? 0 : nil)
          .opacity(hidesEditor ? 0 : 1)
          .allowsHitTesting(!voiceActive)
          .accessibilityHidden(hidesEditor)
          .accessibilityIdentifier("message-input")
      } leading: {
        HStack(spacing: 0) {
          addButton
          taskChip
        }
      } trailing: {
        trailingActions
      } bottomBar: {
        if voiceActive, let voice = draftState.voice {
          ComposerVoiceInputTray(
            voice: voice, canSend: canSendRecording,
            send: { await submit() }, requireSharing: { requireAIDataSharing($0) })
        }
      }
      .chatFeedbackContentAnchor()
      .anchorPreference(key: ComposerSuggestionPresentation.self, value: .bounds) { bounds in
        let editor = draftState.editor
        let content: ComposerSuggestionPresentation.Content
        if editor.workflows.query != nil {
          content = .workflows(editor.workflows)
        } else if editor.mentionQuery != nil, let mentionSource {
          let source = mentionSource.rankingArtifacts(
            models?.snapshot.switches?.isEnabled("artifactMentionRanking") == true)
          let devices = writesDirection ? nil : composerComputers
          content = .mentions(
            draftState, source, devices, modelSelection?.models.artifactDirectory)
        } else {
          return nil
        }
        return ComposerSuggestionPresentation.Presentation(
          bounds: bounds, content: content, isDisabled: isBusy || needsUpgrade)
      }
    }
    .animation(
      !reduceMotion && sendTransition?.hidesBubbleID != nil
        ? sendTransition?.composerAnimation : nil,
      value: hasText
    )
  }
}
