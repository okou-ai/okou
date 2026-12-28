import AppKit
import OkouCore
import SwiftUI

struct SubscriptionSignInSheet: View {
  let setup: DesktopOnboarding
  let provider: SetupSubscription

  private var reconnect: Bool { setup.status(provider) == .reconnect }

  private var title: LocalizedStringKey {
    switch provider {
    case .codex: reconnect ? "Reconnect Codex" : "Connect Codex"
    case .claude: reconnect ? "Reconnect Claude" : "Connect Claude"
    case .google: reconnect ? "Reconnect Gemini" : "Connect your Gemini plan"
    }
  }

  var body: some View {
    VStack(alignment: .leading, spacing: 16) {
      HStack(spacing: 10) {
        provider.logo.frame(width: 20, height: 20)
        Text(title).font(.system(size: 18, weight: .semibold))
        Spacer()
        Button {
          setup.cancelSignIn()
        } label: {
          Label("Close", systemImage: "xmark").labelStyle(.iconOnly).frame(width: 24, height: 24)
        }
        .buttonStyle(.borderless).keyboardShortcut(.cancelAction).help("Close")
      }

      if let session = setup.signIn {
        if let code = session.verificationCode {
          codexApproval(code)
        } else if provider == .claude {
          claudeApproval
        } else {
          GoogleApproval(setup: setup, reconnect: reconnect)
        }
      } else if setup.busy {
        HStack(spacing: 8) {
          ProgressView().controlSize(.small)
          Text("Preparing…").foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity).padding(.vertical, 32)
      } else {
        signInError
        Button {
          setup.connect(provider)
        } label: {
          Text("Try again").frame(maxWidth: .infinity)
        }
        .controlSize(.large)
      }
    }
    .padding(24).frame(width: 448)
  }

  @ViewBuilder
  private func codexApproval(_ code: String) -> some View {
    instructions {
      Text(
        "First copy the device code using the copy button, then open the approval page. Then paste the device code into OpenAI when prompted. Finally approve access and keep this dialog open while Okou finishes the connection."
      )
    }
    HStack(alignment: .top) {
      VStack(alignment: .leading, spacing: 4) {
        Text("Device code").font(.system(size: 12)).foregroundStyle(.secondary)
        Text(code).font(.system(size: 24, weight: .semibold, design: .monospaced))
          .textSelection(.enabled)
      }
      Spacer()
      CopyDeviceCodeButton(code: code)
    }
    .padding(12).card()
    signInError
    approvalButton("Open approval page")
  }

  @ViewBuilder
  private var claudeApproval: some View {
    instructions {
      Text(
        "Sign in with your Claude subscription to use Claude models with Claude Code-backed agents."
      )
      Text(
        "First click Open Claude approval page. Then approve Okou in Claude and copy the authorization code shown after approval. Finally paste that code here and click Connect."
      )
    }
    approvalButton("Open Claude approval page")
    AuthorizationField(setup: setup, google: false)
  }

  @ViewBuilder
  private var signInError: some View {
    if let error = setup.error {
      Text(error).foregroundStyle(.red).fixedSize(horizontal: false, vertical: true)
    }
  }

  private func instructions<Content: View>(@ViewBuilder content: () -> Content) -> some View {
    VStack(alignment: .leading, spacing: 8, content: content)
      .font(.system(size: 12)).foregroundStyle(.secondary).lineSpacing(4)
      .frame(maxWidth: .infinity, alignment: .leading).fixedSize(horizontal: false, vertical: true)
      .padding(12).card()
  }

  private func approvalButton(_ label: LocalizedStringKey) -> some View {
    Button {
      setup.openApprovalPage()
    } label: {
      Text(label).frame(maxWidth: .infinity)
    }
    .controlSize(.large)
  }
}

private struct CopyDeviceCodeButton: View {
  let code: String
  @State private var copied = false

  var body: some View {
    Button {
      NSPasteboard.general.clearContents()
      copied = NSPasteboard.general.setString(code, forType: .string)
    } label: {
      Label(
        copied ? LocalizedStringKey("Copied") : "Copy code",
        systemImage: copied ? "checkmark" : "doc.on.doc"
      )
      .labelStyle(.iconOnly).frame(width: 28, height: 28)
    }
    .buttonStyle(.borderless)
    .help(copied ? LocalizedStringKey("Copied") : "Copy code")
    .task(id: copied) {
      guard copied else { return }
      try? await Task.sleep(for: .seconds(2))
      if !Task.isCancelled { copied = false }
    }
  }
}

private struct AuthorizationField: View {
  let setup: DesktopOnboarding
  let google: Bool
  @State private var code = ""
  @State private var clipboardBlocked = false

  private var empty: Bool { code.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
  private var paste: Bool { google && empty && !clipboardBlocked }

  var body: some View {
    VStack(alignment: .leading, spacing: 8) {
      if !google { Text("Authorization code").fontWeight(.medium) }
      SecureField(
        google ? LocalizedStringKey("Paste the full URL here") : "Paste code from Claude",
        text: $code
      )
      .textFieldStyle(.roundedBorder).controlSize(.large)
      .disabled(setup.busy).onSubmit { setup.submit(code) }
      if clipboardBlocked && empty {
        Text("Clipboard access is blocked. Paste the URL into the field manually.").foregroundStyle(
          .red)
      } else if let error = setup.error {
        Text(error).foregroundStyle(.red)
      } else if google {
        Label("This URL is private. Only paste it here.", systemImage: "lock")
          .font(.caption).foregroundStyle(.secondary)
      }
      Button {
        if paste {
          guard let text = NSPasteboard.general.string(forType: .string),
            !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
          else {
            clipboardBlocked = true
            return
          }
          setup.submit(text)
        } else {
          setup.submit(code)
        }
      } label: {
        HStack {
          if setup.busy {
            ProgressView().controlSize(.small)
            Text("Connecting…")
          } else if paste {
            Label("Paste and connect Gemini", systemImage: "doc.on.clipboard")
          } else {
            Text(google ? LocalizedStringKey("Connect Gemini") : "Connect")
          }
        }.frame(maxWidth: .infinity)
      }
      .buttonStyle(.borderedProminent).controlSize(.large)
      .disabled(setup.busy || (!paste && empty))
    }
  }
}

private struct GoogleApproval: View {
  let setup: DesktopOnboarding
  let reconnect: Bool
  @State private var started = false

  var body: some View {
    VStack(alignment: .leading, spacing: 18) {
      step(1) {
        if started {
          HStack {
            Text("Approve access in Google").fontWeight(.semibold)
            Spacer()
            Button("Open again") { setup.openApprovalPage() }.buttonStyle(.link)
          }
        } else {
          Text("Sign in with Google in a new tab").fontWeight(.semibold)
          Text(
            reconnect
              ? LocalizedStringKey(
                "Approve access with the same Google account you used last time.")
              : "Approve access with a personal Google AI Pro or Ultra account."
          )
          .foregroundStyle(.secondary)
          Button {
            started = setup.openApprovalPage()
          } label: {
            Text("Continue with Google").frame(maxWidth: .infinity)
          }
          .buttonStyle(.borderedProminent).controlSize(.large)
          if let error = setup.error { Text(error).foregroundStyle(.red) }
        }
      }
      step(2) {
        Text("Copy the full URL from the address bar").fontWeight(.semibold)
        Text(
          "After approval, “This site can’t be reached” is expected on localhost. Copy the whole URL, including everything after the question mark."
        )
        .foregroundStyle(.secondary)
        Text("⌘ L → ⌘ C").font(.callout.monospaced()).foregroundStyle(.secondary)
      }
      step(3) {
        Text("Return to Okou and paste the URL").fontWeight(.semibold)
        if started {
          AuthorizationField(setup: setup, google: true)
        } else {
          Button("Already copied it? Paste it here") { started = true }.buttonStyle(.link)
        }
      }
      if !started {
        Divider()
        Label(
          "Internal staff pilot. Google may restrict accounts that are used through third-party clients.",
          systemImage: "info.circle"
        )
        .font(.caption).foregroundStyle(.secondary)
      }
    }
    .fixedSize(horizontal: false, vertical: true)
  }

  private func step<Content: View>(_ number: Int, @ViewBuilder content: () -> Content) -> some View
  {
    HStack(alignment: .top, spacing: 12) {
      Image(systemName: started && number < 3 ? "checkmark.circle" : "\(number).circle")
        .font(.title2).foregroundStyle(.secondary)
      VStack(alignment: .leading, spacing: 6, content: content)
        .frame(maxWidth: .infinity, alignment: .leading)
    }
  }
}
