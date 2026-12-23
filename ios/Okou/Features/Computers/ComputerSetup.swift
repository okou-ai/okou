import CCStateSwiftUI
import ChatData
import SwiftUI

struct ComputerSetupIllustration: View {
  var body: some View {
    Image("ComputerSetup").resizable().scaledToFit()
      .frame(maxWidth: 208, maxHeight: 144)
      .accessibilityHidden(true)
  }
}

struct ComputerSetup: View {
  let resources: RemoteDeviceResources
  let initial: ChatComputerDirectory
  @LoadableValue private var limit: Loadable<Int>
  @State private var linux = false
  @State private var checking = false
  @State private var message: String?
  @State private var original: Set<UUID>
  @Environment(\.dismiss) private var dismiss

  init(resources: RemoteDeviceResources, initial: ChatComputerDirectory) {
    self.resources = resources
    self.initial = initial
    _limit = LoadableValue(task: resources.computerLimit, keepLast: true)
    _original = State(initialValue: Set(initial.mine.compactMap { $0.connection?.id }))
  }

  var body: some View {
    ScrollView {
      VStack(spacing: OkouSpace.lg) {
        if case .loading = limit {
          OkouLoadingRow("\(computerText("Loading computers…"))")
        } else if initial.full(limit: limit.data) {
          Text(computerText("This workspace has reached its computer limit."))
          Text(computerText("Remove a computer before connecting another."))
            .okouSectionNote()
        } else {
          Picker(computerText("System"), selection: $linux) {
            Text(verbatim: "Mac").tag(false)
            Text(verbatim: "Linux").tag(true)
          }
          .pickerStyle(.segmented)
          VStack(alignment: .leading, spacing: OkouSpace.lg) {
            if linux {
              Image("ComputerServer").resizable().scaledToFit()
                .frame(height: 100).frame(maxWidth: .infinity).accessibilityHidden(true)
              step(
                1, computerText("Install Okou Node"),
                computerText(
                  "On Linux, open Okou on the web. Copy and run the Linux command under Connect a device."
                ))
              step(
                2, computerText("Sign in from the terminal"),
                computerText(
                  "Open the sign-in link and choose the same account and workspace as on your phone."
                ))
              step(
                3, computerText("Keep Okou Node running"),
                computerText(
                  "Check the connection below. Servers without a graphical desktop only offer Terminal."
                ))
            } else {
              ComputerSetupIllustration().frame(maxWidth: .infinity)
              step(
                1, computerText("Sign in to Okou Desktop on your Mac"),
                computerText("Use the same account and workspace as on your phone."))
              step(
                2, computerText("Allow remote control"),
                computerText(
                  "In Privacy & Security on your Mac, allow screen recording and accessibility for Okou."
                ))
              step(
                3, computerText("Check the connection on your phone"),
                computerText("Keep your Mac awake and online with Okou Desktop running."))
            }
          }
          .padding(OkouSpace.lg)
          .background(OkouColor.card, in: RoundedRectangle(cornerRadius: OkouRadius.card))
          Button {
            checking = true
          } label: {
            if checking { ProgressView() } else { Text(computerText("Check connection")) }
          }
          .buttonStyle(OkouButtonStyle(isPrimary: true))
          .disabled(checking)
          .accessibilityIdentifier("computers-check")
          if let message { Text(message).okouSectionNote() }
        }
      }
      .padding(OkouSpace.lg)
      .frame(maxWidth: OkouControl.readableWidth)
      .frame(maxWidth: .infinity)
    }
    .background(OkouGroupedColor.background)
    .navigationTitle(computerText("Connect a computer"))
    .navigationBarTitleDisplayMode(.inline)
    .task(id: checking) {
      guard checking else { return }
      do {
        let result = try await resources.checkComputers()
        try Task.checkCancellation()
        if result.mine.contains(where: { entry in
          !entry.isAndroid && entry.connection.map { !original.contains($0.id) } == true
        }) {
          dismiss()
          return
        }
        message = computerText("No new computer found. Check the workspace and try again.")
      } catch {
        guard !Task.isCancelled else { return }
        message = computerText("Couldn’t check the connection. Try again.")
      }
      checking = false
    }
  }

  private func step(_ number: Int, _ title: String, _ explanation: String) -> some View {
    HStack(alignment: .top, spacing: OkouSpace.md) {
      Text(verbatim: "\(number)").font(.okou(.footnote))
        .frame(width: OkouSpace.xxl, height: OkouSpace.xxl)
        .background(OkouGroupedColor.background, in: Circle())
      VStack(alignment: .leading, spacing: OkouSpace.xs) {
        Text(title).font(.okou(.headline))
        Text(explanation).font(.okou(.subheadline)).foregroundStyle(OkouColor.mutedForeground)
      }
    }
  }
}
