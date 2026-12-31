import ChatData
import SafariServices
import SwiftUI

struct ConnectorAuthorizationSheet: View {
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  @Bindable var flow: ConnectorAuthorizationFlow
  let store: ConnectorActionStore

  var body: some View {
    NavigationStack {
      Form {
        Section {
          HStack {
            if let icon = flow.status.builtin?.icon {
              OkouLogoTile(size: OkouControl.logoTile) { ConnectorLogo(icon: icon) }
            }
            Text(flow.status.label).font(.okou(.headline))
          }
          if let account = flow.status.account {
            LabeledContent("Account", value: account.label).textSelection(.enabled)
            if let identity = account.externalEmail ?? account.externalUsername
              ?? account.externalId, identity != account.label
            {
              LabeledContent("Service account", value: identity).textSelection(.enabled)
            }
          }
        } footer: {
          if let description = flow.status.builtin?.description {
            Text(description).okouSectionNote()
          } else {
            Text("Connect this account to make it available in your account settings.")
              .okouSectionNote()
          }
        }
        if let changes = flow.scopeChanges {
          if !changes.addedScopes.isEmpty {
            Section(String(localized: "New permissions", table: "Connectors")) {
              ForEach(changes.addedScopes, id: \.self) { Text($0).textSelection(.enabled) }
            }
          }
          if !changes.removedScopes.isEmpty {
            Section(String(localized: "Removed permissions", table: "Connectors")) {
              ForEach(changes.removedScopes, id: \.self) { Text($0).textSelection(.enabled) }
            }
          }
        }
        if flow.status.builtin != nil, showsMethodDetails {
          Section {
            if flow.availableMethods.count > 1 {
              Picker("Method", selection: $flow.methodID) {
                ForEach(flow.availableMethods) { method in
                  Text(method.label).tag(method.id)
                }
              }
              .okouValuePicker().disabled(flow.busy || flow.waiting)
            }
            if let description = flow.method?.description {
              Text(description).font(.okou(.footnote))
            }
            ForEach(flow.method?.manualFields ?? []) { field in
              credential(field.label, key: field.id, secret: field.inputType == "password")
                .disabled(flow.busy || flow.waiting)
            }
            ForEach(flow.method?.startOptions ?? []) { option in
              Picker(
                option.label,
                selection: Binding(
                  get: { flow.options[option.id] ?? option.defaultValue ?? "" },
                  set: { flow.options[option.id] = $0 })
              ) {
                ForEach(option.options, id: \.value) { Text($0.label).tag($0.value) }
              }
              .okouValuePicker()
              .disabled(flow.busy || flow.waiting)
            }
            if flow.status.builtin?.connectNotice == "google-security-warning" {
              Text(
                "Google may show a security warning for this connection. Review the requested access before continuing."
              )
              .font(.okou(.footnote))
            }
          } header: {
            Text(methodSectionTitle).okouSectionHeader()
          }
        } else if let custom = flow.status.custom, !custom.usesBrowserAuthorization {
          Section {
            ForEach(custom.fields) { field in
              credential(field.label, key: field.key, secret: field.kind == "secret")
                .disabled(flow.busy || flow.waiting)
              if let description = field.description { Text(description).font(.okou(.footnote)) }
            }
          } header: {
            Text("Connection details").okouSectionHeader()
          }
        }
        if flow.waiting {
          Section {
            if let code = flow.session?.userCode {
              LabeledContent("Verification code", value: code).textSelection(.enabled)
            }
            if flow.isExternalCode {
              SecureField("Authorization code", text: $flow.code)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
            } else {
              Label("Waiting for authorization…", okouSymbol: "clock")
            }
            if let url = flow.session?.authorizationUrl ?? flow.session?.verificationUriComplete
              ?? flow.session?.verificationUri
            {
              Button("Open authorization page") { flow.browserURL = url }
                .disabled(flow.busy)
            }
          } header: {
            Text("Finish authorization").okouSectionHeader()
          }
        }
        if let error = flow.error {
          Section {
            OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
          }
        }
        if let notice = flow.notice {
          Section {
            OkouApprovalStatusRow(message: notice, icon: "info", tone: .muted)
          }
        }
      }
      .okouGroupedBackground()
      .listSectionSpacing(OkouSpace.lg)
      .safeAreaInset(edge: .bottom, spacing: 0) {
        OkouSheetActionDock {
          Button {
            requireAIDataSharing { store.submit() }
          } label: {
            ChatSettingsActionLabel(title: confirmationTitle, isBusy: flow.busy)
          }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
          .disabled(!flow.canSubmit)
          .accessibilityIdentifier("connector-confirm")
        }
      }
      .navigationTitle(Text("Connect service"))
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        OkouCloseToolbarItem { store.cancel() }
      }
      .onChange(of: flow.methodID) { _, _ in
        flow.values = [:]
        flow.options = [:]
      }
    }
    .presentationDetents([.medium, .large])
    .presentationDragIndicator(.visible)
    .okouSheetBackground()
  }
  private var showsMethodDetails: Bool {
    flow.availableMethods.count > 1 || flow.method?.description != nil
      || flow.method?.manualFields.isEmpty == false || flow.method?.startOptions.isEmpty == false
      || flow.status.builtin?.connectNotice != nil
  }
  private var methodSectionTitle: LocalizedStringKey {
    flow.availableMethods.count > 1 ? "Connection method" : "Connection details"
  }
  private var confirmationTitle: LocalizedStringKey {
    if flow.busy {
      return flow.isExternalCode ? "Submitting code…" : "Connecting…"
    }
    if flow.isExternalCode { return "Submit code" }
    return flow.status.account == nil ? "Connect" : "Reconnect"
  }

  @ViewBuilder private func credential(_ label: String, key: String, secret: Bool) -> some View {
    let value = Binding(get: { flow.values[key] ?? "" }, set: { flow.values[key] = $0 })
    if secret {
      SecureField(label, text: value).textInputAutocapitalization(.never).autocorrectionDisabled()
    } else {
      TextField(label, text: value).textInputAutocapitalization(.never).autocorrectionDisabled()
    }
  }
}

struct ConnectorSafariView: UIViewControllerRepresentable {
  let url: URL
  let onDone: () -> Void
  func makeCoordinator() -> Coordinator { Coordinator(onDone: onDone) }
  func makeUIViewController(context: Context) -> SFSafariViewController {
    let controller = SFSafariViewController(url: url)
    controller.delegate = context.coordinator
    return controller
  }
  func updateUIViewController(_ controller: SFSafariViewController, context: Context) {}
  final class Coordinator: NSObject, SFSafariViewControllerDelegate {
    let onDone: () -> Void
    init(onDone: @escaping () -> Void) { self.onDone = onDone }
    func safariViewControllerDidFinish(_ controller: SFSafariViewController) { onDone() }
  }
}
