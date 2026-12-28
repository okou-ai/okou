import CCStateSwiftUI
import ChatData
import SwiftUI

struct BrowserUserActionCard: View {
  let store: BrowserUserActionStore
  let loadsState: Bool
  @Environment(\.scenePhase) private var scenePhase

  var body: some View {
    StoreProvider(store.stateStore) {
      BrowserUserActionCardPhase(store: store, loadsState: loadsState)
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active && loadsState { Task { await store.refresh() } }
    }
    .accessibilityElement(children: .contain)
  }
}

private struct BrowserUserActionCardPhase: View {
  let store: BrowserUserActionStore
  let loadsState: Bool
  @LoadableValue private var presentation: Loadable<BrowserUserActionStore.Presentation>

  init(store: BrowserUserActionStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _presentation = LoadableValue(store.presentation)
  }

  var body: some View {
    if loadsState, let current = presentation.data, current.isActive {
      BrowserUserActionCardValue(store: store, presentation: current)
    } else {
      BrowserUserActionCardContent(
        store: store, lookup: nil, loading: true,
        presentation: BrowserUserActionStore.Presentation(), loadError: nil)
    }
  }
}

private struct BrowserUserActionCardValue: View {
  let store: BrowserUserActionStore
  let presentation: BrowserUserActionStore.Presentation
  @LoadableValue private var value: Loadable<ChatBrowserUserActionLookup>

  init(store: BrowserUserActionStore, presentation: BrowserUserActionStore.Presentation) {
    self.store = store
    self.presentation = presentation
    _value = LoadableValue(task: store.lookup, keepLast: true)
  }

  var body: some View {
    BrowserUserActionCardContent(
      store: store, lookup: value.error == nil ? value.data : nil,
      loading: value.state == .loading, presentation: presentation,
      loadError: value.error.map(ChatRequestFailure.message(for:)))
  }
}

private struct BrowserUserActionCardContent: View {
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  let store: BrowserUserActionStore
  let lookup: ChatBrowserUserActionLookup?
  let loading: Bool
  let presentation: BrowserUserActionStore.Presentation
  let loadError: String?
  @State private var showsDetails = false
  @State private var preflightAction: ChatBrowserUserAction?
  @State private var textValues: [String: String] = [:]
  @State private var boolValues: [String: Bool] = [:]
  @State private var selectValues: [String: Set<Int>] = [:]
  @State private var radioValues: [String: Int] = [:]

  private var error: String? { loadError ?? presentation.error }
  private var action: ChatBrowserUserAction? {
    guard case .action(let value) = lookup else { return nil }
    if value.state == .pending, let preflightAction { return preflightAction }
    return value
  }
  private var hasUnsupportedFileField: Bool {
    action?.fields.contains(where: { $0.fieldKind == .file }) == true
  }

  var body: some View {
    Button {
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: action?.title ?? String(localized: "Browser input required"), icon: "globe",
        subtitle: action?.siteOrigin.host, status: summaryStatus
      )
    }
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
    .accessibilityIdentifier("browser-user-action-card")
    .sheet(isPresented: $showsDetails) {
      OkouApprovalSheet(
        title: action?.title ?? String(localized: "Browser input")
      ) {
        if error == nil, presentation.preflightFailed {
          Section {
            OkouApprovalStatusRow(
              message: String(
                localized:
                  "The browser page changed and can no longer accept these inputs. Refresh or open on Web."
              ),
              icon: "circle-alert", tone: .warning)
          }
        } else if error == nil, let statusRow = terminalStatusRow {
          Section {
            OkouApprovalStatusRow(
              message: statusRow.message, icon: statusRow.icon, tone: statusRow.tone)
          }
        }
        if let action {
          Section {
            OkouApprovalDetailRow(
              title: "Website", value: action.siteOrigin.host ?? action.siteOrigin.absoluteString)
            if let reason = action.reason, !reason.isEmpty {
              Text(verbatim: reason).font(.okou(.body)).textSelection(.enabled)
            }
          } footer: {
            Text("Values are filled directly into the browser form and are never sent to chat.")
              .okouSectionNote()
          }
          if action.state == .pending && !presentation.preflightFailed {
            Section {
              ForEach(action.fields) { field in
                fieldControl(field)
              }
            } header: {
              Text("Requested inputs").okouSectionHeader()
            }
          }
        }
        Section {
          OkouApprovalLinkRow(title: "Open on Web", destination: store.link.originalURL)
        }
      } footer: {
        if let error {
          OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
        }
        footerActions
      }
      .task(id: showsDetails) {
        guard showsDetails, action?.state == .pending else { return }
        if let verified = await store.preflight() {
          preflightAction = verified
          seedDefaults(for: verified)
        }
      }
    }
  }

  private func seedDefaults(for action: ChatBrowserUserAction) {
    for field in action.fields {
      switch field.fieldKind {
      case .checkbox:
        if boolValues[field.key] == nil { boolValues[field.key] = field.control.checked ?? false }
      case .select:
        if selectValues[field.key] == nil {
          let selected = (field.control.options ?? []).filter(\.selected).map(\.index)
          selectValues[field.key] = Set(selected)
        }
      case .radio:
        if radioValues[field.key] == nil {
          radioValues[field.key] =
            field.control.radioOptions?.first(where: \.selected)?.index ?? -1
        }
      case .range:
        if textValues[field.key] == nil { textValues[field.key] = field.control.rangeValue ?? "" }
      case .color:
        if textValues[field.key] == nil {
          textValues[field.key] = field.control.colorValue ?? "#000000"
        }
      default: break
      }
    }
  }

  @ViewBuilder private func fieldControl(_ field: ChatBrowserUserAction.Field) -> some View {
    VStack(alignment: .leading, spacing: OkouSpace.xs) {
      if field.fieldKind == .checkbox {
        Toggle(
          field.label,
          isOn: Binding(
            get: { boolValues[field.key] ?? field.control.checked ?? false },
            set: { boolValues[field.key] = $0 })
        )
        .tint(OkouColor.primary400)
      } else if field.fieldKind == .select, let options = field.control.options {
        selectControl(field, options: options)
      } else if field.fieldKind == .radio, let options = field.control.radioOptions {
        radioControl(field, options: options)
      } else if field.fieldKind == .file {
        Text(verbatim: field.label).font(.okou(.subheadline).weight(.medium))
        Text("File inputs can be completed by opening this request on Web.")
          .okouSectionNote()
      } else {
        scalarControl(field)
      }
      if let description = field.description, !description.isEmpty {
        Text(verbatim: description).okouSectionNote()
      }
    }
    .padding(.vertical, OkouSpace.xs)
  }

  @ViewBuilder private func scalarControl(_ field: ChatBrowserUserAction.Field) -> some View {
    let binding = Binding(
      get: { textValues[field.key] ?? "" }, set: { textValues[field.key] = $0 })
    Text(verbatim: field.required ? "\(field.label) *" : field.label)
      .font(.okou(.footnote).weight(.medium))
      .foregroundStyle(OkouColor.mutedForeground)
    if field.fieldKind == .password {
      SecureField(field.label, text: binding)
        .textContentType(.password)
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
    } else if field.fieldKind == .oneTimeCode {
      TextField(field.label, text: binding)
        .textContentType(.oneTimeCode)
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
    } else if field.fieldKind == .username {
      TextField(field.label, text: binding)
        .textContentType(.username)
        .keyboardType(field.control.inputType == "email" ? .emailAddress : .default)
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
    } else {
      TextField(field.label, text: binding)
        .keyboardType(field.fieldKind == .number ? .decimalPad : .default)
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
    }
  }

  @ViewBuilder private func selectControl(
    _ field: ChatBrowserUserAction.Field, options: [ChatBrowserUserAction.SelectOption]
  ) -> some View {
    if field.control.multiple == true {
      Text(verbatim: field.label).font(.okou(.footnote).weight(.medium))
        .foregroundStyle(OkouColor.mutedForeground)
      ForEach(options) { option in
        let selected = selectValues[field.key]?.contains(option.index) == true
        Button {
          var current = selectValues[field.key] ?? []
          if selected { current.remove(option.index) } else { current.insert(option.index) }
          selectValues[field.key] = current
        } label: {
          HStack {
            Text(verbatim: option.label).foregroundStyle(OkouColor.foreground)
            Spacer()
            if selected { OkouIcon("check", size: OkouIconSize.inline) }
          }
        }
        .okouPlainButtonStyle()
        .disabled(option.disabled)
      }
    } else {
      Picker(
        field.label,
        selection: Binding(
          get: { selectValues[field.key]?.first ?? options.first(where: \.selected)?.index ?? -1 },
          set: { selectValues[field.key] = $0 >= 0 ? [$0] : [] })
      ) {
        Text("Select…").tag(-1)
        ForEach(options) { option in Text(verbatim: option.label).tag(option.index) }
      }
      .okouValuePicker()
    }
  }

  @ViewBuilder private func radioControl(
    _ field: ChatBrowserUserAction.Field, options: [ChatBrowserUserAction.RadioOption]
  ) -> some View {
    Text(verbatim: field.label).font(.okou(.footnote).weight(.medium))
      .foregroundStyle(OkouColor.mutedForeground)
    ForEach(options) { option in
      let selected = (radioValues[field.key] ?? -1) == option.index
      Button {
        radioValues[field.key] = option.index
      } label: {
        HStack {
          Text(verbatim: option.label).foregroundStyle(OkouColor.foreground)
          Spacer()
          if selected { OkouIcon("check", size: OkouIconSize.inline) }
        }
      }
      .okouPlainButtonStyle()
      .disabled(option.disabled)
    }
  }

  private func buildSubmissions(for action: ChatBrowserUserAction)
    -> [ChatBrowserUserActionSubmission]
  {
    action.fields.compactMap { field in
      switch field.fieldKind {
      case .checkbox:
        return .checkbox(
          key: field.key,
          checked: boolValues[field.key] ?? field.control.checked ?? false,
          observedChecked: field.control.checked ?? false)
      case .select:
        guard let fingerprint = field.control.optionSetFingerprint else { return nil }
        return .select(
          key: field.key, optionIndexes: Array(selectValues[field.key] ?? []).sorted(),
          optionSetFingerprint: fingerprint)
      case .radio:
        guard let fingerprint = field.control.radioGroupFingerprint else { return nil }
        let observed = field.control.radioOptions?.first(where: \.selected)?.index ?? -1
        return .radio(
          key: field.key, memberIndex: radioValues[field.key] ?? observed,
          observedSelectedIndex: observed, groupFingerprint: fingerprint)
      case .range:
        let observed = field.control.rangeValue ?? ""
        return .range(
          key: field.key, observedValue: observed, observedMin: field.control.min,
          observedMax: field.control.max, observedStep: field.control.step,
          value: textValues[field.key] ?? observed)
      case .color:
        let observed = field.control.colorValue ?? "#000000"
        return .color(
          key: field.key, observedColor: observed, value: textValues[field.key] ?? observed)
      case .file:
        return nil
      default:
        return .scalar(key: field.key, value: textValues[field.key] ?? "")
      }
    }
  }

  private var canSubmit: Bool {
    guard let action, action.state == .pending, !presentation.preflightFailed,
      !presentation.isPreflighting, !presentation.isWorking, !hasUnsupportedFileField
    else { return false }
    return action.fields.allSatisfy { field in
      guard field.required else { return true }
      switch field.fieldKind {
      case .checkbox: return true
      case .select: return !(selectValues[field.key] ?? []).isEmpty
      case .radio: return (radioValues[field.key] ?? -1) >= 0
      case .file: return false
      default:
        return !(textValues[field.key] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
          .isEmpty
      }
    }
  }

  private struct StatusBanner {
    let message: String
    let icon: String
    let tone: OkouApprovalStatusRow.Tone
  }

  private var terminalStatusRow: StatusBanner? {
    if case .expired = lookup {
      return StatusBanner(
        message: String(localized: "This browser input request expired."), icon: "circle-alert",
        tone: .muted)
    }
    if case .unavailable = lookup {
      return StatusBanner(
        message: String(localized: "This browser input request is unavailable."),
        icon: "circle-alert", tone: .muted)
    }
    guard let action else { return nil }
    switch action.state {
    case .succeeded:
      return StatusBanner(
        message: action.callbackDelivered == true
          ? String(localized: "Filled · Chat continued") : String(localized: "Values filled"),
        icon: "circle-check", tone: .success)
    case .cancelled:
      return StatusBanner(message: String(localized: "Cancelled"), icon: "circle-x", tone: .muted)
    case .applying:
      return StatusBanner(
        message: String(localized: "Filling browser form…"), icon: "clock", tone: .muted)
    case .stale:
      return StatusBanner(
        message: String(localized: "The browser page changed before values were filled."),
        icon: "circle-alert", tone: .warning)
    case .uncertain:
      return StatusBanner(
        message: String(localized: "Unable to confirm whether the website accepted the input."),
        icon: "circle-alert", tone: .warning)
    case .pending: return nil
    }
  }

  private var summaryStatus: String {
    if presentation.isWorking { return String(localized: "Filling form…") }
    if loading { return String(localized: "Loading request…") }
    if error != nil { return String(localized: "Check request status") }
    if let terminal = terminalStatusRow { return terminal.message }
    return String(localized: "Fill requested inputs")
  }

  private func fillAndReturn(_ action: ChatBrowserUserAction) async {
    let values = buildSubmissions(for: action)
    guard await store.submit(values: values), !Task.isCancelled else { return }
    showsDetails = false
    preflightAction = nil
    textValues.removeAll()
    boolValues.removeAll()
    selectValues.removeAll()
    radioValues.removeAll()
  }

  @ViewBuilder private var footerActions: some View {
    if loading || presentation.isPreflighting {
      OkouLoadingRow(
        presentation.isPreflighting ? "Checking browser page…" : "Loading request…")
    } else if let action, action.state == .pending, !presentation.preflightFailed,
      !hasUnsupportedFileField
    {
      HStack(spacing: OkouSpace.sm) {
        Button("Cancel") { requireAIDataSharing { Task { await store.cancelRequest() } } }
          .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true, isCapsule: true))
          .disabled(presentation.isWorking)
        Button {
          requireAIDataSharing { Task { await fillAndReturn(action) } }
        } label: {
          ChatSettingsActionLabel(title: "Fill & return", isBusy: presentation.isWorking)
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
        .disabled(!canSubmit)
        .accessibilityIdentifier("browser-user-action-submit")
      }
    } else {
      Button("Done") { showsDetails = false }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
    }
  }
}
