import AppKit
import OkouCore
import SwiftUI
import UniformTypeIdentifiers

struct DesktopOnboardingView: View {
  let setup: DesktopOnboarding
  @State private var authorizationCode = ""
  @State private var hoveredProvider: SetupSubscription?
  @State private var hoveringProject = false

  var body: some View {
    VStack(alignment: .leading, spacing: 8) {
      HStack(alignment: .top, spacing: 12) {
        panel("Connect models") {
          VStack(spacing: 0) {
            ForEach(setup.providers, id: \.self) { provider in
              if provider != setup.providers.first { Divider().padding(.leading, 38) }
              subscriptionRow(provider)
            }
          }
        }
        .frame(width: 320)
        panel("Import local project") { projectButton }
      }
      if let error = setup.error, setup.signIn == nil {
        HStack {
          Label(error, systemImage: "exclamationmark.circle").foregroundStyle(.red)
          Spacer()
          Button("Try again") { setup.refreshSubscriptions() }.disabled(setup.busy)
        }
      }
      if let error = setup.projectError {
        Label(error, systemImage: "exclamationmark.circle").foregroundStyle(.red)
      }
    }
    .onAppear { setup.refreshSubscriptions() }
    .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification))
    {
      _ in setup.refreshSubscriptions()
    }
    .sheet(
      isPresented: Binding(
        get: { setup.signIn != nil },
        set: { if !$0 { setup.cancelSignIn() } }
      )
    ) {
      if let session = setup.signIn {
        VStack(alignment: .leading, spacing: 16) {
          signIn(session)
          if let error = setup.error {
            Label(error, systemImage: "exclamationmark.circle").foregroundStyle(.red)
          }
        }
        .padding(24).frame(width: 420)
      }
    }
    .onChange(of: setup.signIn?.provider) { _, _ in authorizationCode = "" }
  }

  private func panel<Content: View>(
    _ title: LocalizedStringKey, @ViewBuilder content: () -> Content
  ) -> some View {
    VStack(alignment: .leading, spacing: 6) {
      HStack {
        Text(title).font(.system(size: 16, weight: .semibold))
        Spacer()
        Text("Optional").font(.system(size: 12)).foregroundStyle(.secondary)
      }
      content()
    }
    .padding(.horizontal, 17).padding(.vertical, 13)
    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading).card()
  }

  @ViewBuilder
  private func subscriptionRow(_ provider: SetupSubscription) -> some View {
    let status = setup.status(provider)
    let row = HStack(spacing: 11) {
      provider.logo.resizable().scaledToFit().frame(width: 27, height: 27)
        .accessibilityHidden(true)
      VStack(alignment: .leading, spacing: 2) {
        Text(provider.rawValue).font(.system(size: 14, weight: .semibold))
        Text(provider.plan).font(.system(size: 12)).foregroundStyle(.secondary)
      }
      Spacer(minLength: 4)
      switch status {
      case .checking:
        if setup.busy { ProgressView().controlSize(.small) }
      case .connected:
        Label("Connected", systemImage: "checkmark.circle").foregroundStyle(.green)
      case .connect, .reconnect:
        HStack(spacing: 4) {
          Text(status == .reconnect ? LocalizedStringKey("Reconnect") : "Connect")
          Image(systemName: "arrow.up.right").font(.system(size: 11))
        }
        .foregroundStyle(Color.accentColor)
        .padding(.horizontal, 10).frame(height: 28)
        .background(Color.accentColor.opacity(0.09), in: RoundedRectangle(cornerRadius: 7))
      }
    }
    .frame(minHeight: setup.providers.count > 2 ? 42 : 49)
    .contentShape(Rectangle())
    if status == .connected || status == .checking {
      row
    } else {
      Button {
        setup.connect(provider)
      } label: {
        row
      }
      .buttonStyle(.plain)
      .background(
        Color.primary.opacity(hoveredProvider == provider ? 0.05 : 0),
        in: RoundedRectangle(cornerRadius: 7)
      )
      .onHover { hoveredProvider = $0 ? provider : nil }
      .disabled(setup.busy)
    }
  }

  private var projectButton: some View {
    Button {
      let panel = NSOpenPanel()
      panel.title = String(localized: "Import local project")
      panel.prompt = String(localized: "Import")
      panel.message = String(
        localized: "Okou will link this folder to a project when your Mac goes online.")
      panel.canChooseDirectories = true
      panel.canChooseFiles = false
      panel.allowsMultipleSelection = false
      panel.directoryURL = setup.folder
      if panel.runModal() == .OK, let folder = panel.url { setup.selectFolder(folder) }
    } label: {
      VStack(spacing: 5) {
        Image(nsImage: NSWorkspace.shared.icon(for: .folder))
          .resizable().scaledToFit().frame(width: 42, height: 42)
        if let folder = setup.folder {
          Text(folder.lastPathComponent).fontWeight(.semibold).lineLimit(1)
            .truncationMode(.middle).help(folder.path)
          Text("Import when online · Change folder").font(.caption).foregroundStyle(.secondary)
        } else {
          Text("Import folder…").fontWeight(.medium).foregroundStyle(Color.accentColor)
        }
      }
      .frame(maxWidth: .infinity, maxHeight: .infinity)
      .background(
        Color.accentColor.opacity(hoveringProject ? 0.1 : 0.045),
        in: RoundedRectangle(cornerRadius: 9)
      )
      .overlay {
        RoundedRectangle(cornerRadius: 9)
          .strokeBorder(
            Color.accentColor.opacity(0.38), style: StrokeStyle(lineWidth: 1, dash: [4, 3]))
      }
      .contentShape(Rectangle())
    }
    .buttonStyle(.plain)
    .onHover { hoveringProject = $0 }
    .frame(height: setup.providers.count > 2 ? 128 : 99)
    .overlay(alignment: .topTrailing) {
      if setup.folder != nil {
        Button {
          setup.selectFolder(nil)
        } label: {
          Label("Cancel import", systemImage: "xmark.circle.fill").labelStyle(.iconOnly)
        }
        .buttonStyle(.borderless).help("Cancel import").padding(8)
      }
    }
  }

  @ViewBuilder
  private func signIn(_ session: SetupSignIn) -> some View {
    Text("Connect \(session.provider.rawValue)").font(.title.bold())
    if let code = session.verificationCode {
      Text("Enter this code in your browser, then return to Okou.").foregroundStyle(.secondary)
      HStack(spacing: 16) {
        Text(code).font(.title.monospaced()).textSelection(.enabled)
        Button("Copy code") {
          NSPasteboard.general.clearContents()
          NSPasteboard.general.setString(code, forType: .string)
        }
        if setup.busy { ProgressView().controlSize(.small) }
      }
    } else {
      if session.provider == .google {
        Text("After signing in, paste the final redirect URL or code here.").foregroundStyle(
          .secondary)
      } else {
        Text("Paste the authorization code from Claude here.").foregroundStyle(.secondary)
      }
      SecureField("Authorization code", text: $authorizationCode)
        .textFieldStyle(.roundedBorder).disabled(setup.busy)
        .onSubmit { setup.submit(authorizationCode) }
    }
    HStack {
      Button("Open in browser") { setup.reopenSignIn() }
      Spacer()
      Button("Cancel") { setup.cancelSignIn() }
      if session.verificationCode == nil {
        Button("Continue") { setup.submit(authorizationCode) }
          .buttonStyle(.borderedProminent)
          .disabled(
            setup.busy || authorizationCode.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
      }
    }
  }
}

extension SetupSubscription {
  fileprivate var logo: Image {
    switch self {
    case .codex: Image("openai").renderingMode(.template)
    case .claude: Image("anthropic")
    case .google: Image("google")
    }
  }

  fileprivate var plan: LocalizedStringKey {
    switch self {
    case .codex: "ChatGPT subscription"
    case .claude: "Claude subscription"
    case .google: "Google AI subscription"
    }
  }
}
