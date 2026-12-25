import AppKit
import OkouCore
import SwiftUI

struct DesktopOnboardingView: View {
  @ObservedObject var model: DesktopModel
  let setup: DesktopOnboarding
  @State private var authorizationCode = ""

  var body: some View {
    VStack(alignment: .leading, spacing: 14) {
      switch setup.step {
      case .subscription:
        if let session = setup.signIn {
          signIn(session)
        } else {
          subscriptions
        }
      case .project: project
      case .permissions: launch
      }
      if let error = setup.error {
        Label(error, systemImage: "exclamationmark.circle").foregroundStyle(.red)
          .fixedSize(horizontal: false, vertical: true)
      }
    }
    .onAppear {
      if setup.step == .subscription && !setup.subscriptionsLoaded { setup.refreshSubscriptions() }
    }
    .onChange(of: setup.signIn?.provider) { _, _ in authorizationCode = "" }
  }

  private var subscriptions: some View {
    Group {
      Text("Use your AI subscription").font(.title.bold())
      Text("Sign in through your browser. Tasks that use this plan count toward its limits.")
        .foregroundStyle(.secondary)
      if setup.subscriptionsLoaded {
        ForEach(setup.providers, id: \.self) { provider in
          HStack {
            Text(provider.rawValue).fontWeight(.medium)
            Spacer()
            if setup.connected(provider) {
              Label("Connected", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
            } else {
              Button("Connect") { setup.connect(provider) }
                .accessibilityLabel("Connect \(provider.rawValue)")
            }
          }
          .frame(minHeight: 32)
          Divider()
        }
      } else if !setup.busy {
        Button("Try again") { setup.refreshSubscriptions() }
      }
      HStack {
        if setup.busy { ProgressView().controlSize(.small) }
        Spacer()
        if setup.hasSubscription {
          Button("Continue") { setup.chooseProject() }.buttonStyle(.borderedProminent)
        } else {
          Button("Skip for now") { setup.chooseProject() }
        }
      }
    }
    .disabled(setup.busy && setup.subscriptionsLoaded)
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

  private var project: some View {
    Group {
      Text("Choose a project folder").font(.title.bold())
      Text(
        "When you open Okou, it will link this folder on your Mac to a project in your workspace."
      )
      .foregroundStyle(.secondary)
      if let folder = setup.folder { folderLabel(folder) }
      HStack {
        Button("Back") { setup.back() }
        Spacer()
        Button("Skip for now") { setup.selectFolder(nil) }
        Button("Choose folder…") {
          let panel = NSOpenPanel()
          panel.canChooseDirectories = true
          panel.canChooseFiles = false
          panel.allowsMultipleSelection = false
          panel.directoryURL = setup.folder
          if panel.runModal() == .OK, let folder = panel.url { setup.selectFolder(folder) }
        }.buttonStyle(.borderedProminent)
      }
    }
  }

  private func folderLabel(_ folder: URL) -> some View {
    Label(folder.path, systemImage: "folder")
      .lineLimit(1).truncationMode(.middle).help(folder.path)
  }

  private var launch: some View {
    Group {
      if let folder = setup.folder {
        Text("Start your first project chat").font(.title.bold())
        folderLabel(folder)
        Text("Try asking “What does this project do?”").foregroundStyle(.secondary)
      } else {
        Text("Your Mac is ready").font(.title.bold())
      }
      HStack {
        Button("Back") { setup.back() }
        Spacer()
        if model.runtime.status == "online", model.runtime.hostId != nil {
          if setup.busy { ProgressView().controlSize(.small) }
          Button("Open Okou") { setup.openOkou() }.buttonStyle(.borderedProminent)
        } else if model.online {
          ProgressView().controlSize(.small)
          Text(model.statusLabel).foregroundStyle(.secondary)
        } else {
          Button("Go online") { model.goOnline() }
            .disabled(model.runtime.status == "disabled")
        }
      }
      .disabled(setup.busy)
    }
  }
}
