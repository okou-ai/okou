import CCStateSwiftUI
import ChatData
import SwiftUI

struct ChatComputerPicker: View {
  let resources: RemoteDeviceResources
  @LoadableValue private var directory: Loadable<ChatComputerDirectory>
  @Environment(\.dismiss) private var dismiss
  @State private var preview: UUID?
  @State private var selection: ComputerSelection?
  @State private var input = ComputerInput()
  @State private var previewState = ComputerFrame()
  @State private var retry = 0

  init(resources: RemoteDeviceResources) {
    self.resources = resources
    _directory = LoadableValue(task: resources.computers, keepLast: true)
  }

  var body: some View {
    NavigationStack {
      Group {
        switch directory {
        case .loading: ProgressView()
        case .hasError: ComputerLoadError(resources: resources)
        case .hasData(let snapshot):
          if let entry = snapshot.computers.first(where: { $0.id == preview }),
            let desktop = entry.session(.desktop)
          {
            readOnly(entry, desktop: desktop)
          } else {
            picker(snapshot).navigationTitle(computerText("Computers"))
          }
        }
      }
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button {
            dismiss()
          } label: {
            OkouToolbarIcon("x")
          }
          .accessibilityLabel(computerText("Back to chat"))
        }
      }
    }
    .presentationDetents([.medium, .large])
    .presentationDragIndicator(.visible)
    .onAppear { resources.refresh() }
    .fullScreenCover(item: $selection, onDismiss: dismiss.callAsFunction) { selected in
      ComputerSessionView(resources: resources, selection: selected, inChat: true)
    }
  }

  private func picker(_ snapshot: ChatComputerDirectory) -> some View {
    List {
      if snapshot.computers.isEmpty {
        Text(computerText("Connect a computer in Settings to use it here."))
      } else {
        ForEach(snapshot.computers) { computer in
          Button {
            if computer.canOpenDesktop {
              preview = computer.id
            } else {
              preview = nil
              selection = ComputerSelection(computer: computer, mode: .terminal)
            }
          } label: {
            ComputerLabel(computer: computer, chevron: true)
          }
          .disabled(!computer.canOpenTerminal && !computer.canOpenDesktop)
        }
      }
    }
    .refreshable { await resources.reload() }
  }

  private func updatePreview(_ value: ComputerFrame) { previewState = value }

  private func readOnly(_ computer: ChatComputer, desktop: ChatComputer.Session) -> some View {
    ScrollView {
      VStack(spacing: OkouSpace.sm) {
        Text(computerText("View only")).okouSectionNote().frame(
          maxWidth: .infinity, alignment: .leading)
        ZStack {
          OkouMediaColor.scrim
          if selection == nil {
            ComputerSurface(
              resources: resources, session: desktop, input: input,
              watching: true, resume: "", changed: updatePreview
            )
            .id(retry)
            .allowsHitTesting(false)
          }
          if let failure = previewState.failure {
            VStack {
              Text(failure).foregroundStyle(OkouMediaColor.foreground)
              Button(computerText("Try again")) {
                previewState = ComputerFrame()
                retry += 1
              }
            }
          } else if previewState.phase == "connecting" {
            ProgressView().tint(OkouMediaColor.foreground)
          }
        }
        .aspectRatio(1.65, contentMode: .fit)
        .clipShape(RoundedRectangle(cornerRadius: OkouRadius.control))
        Button(computerText("Control desktop")) {
          preview = nil
          selection = ComputerSelection(computer: computer, mode: .desktop)
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true))
        .disabled(previewState.phase != "watching")
        if computer.canOpenTerminal {
          Button(computerText("Open terminal")) {
            preview = nil
            selection = ComputerSelection(computer: computer, mode: .terminal)
          }
          .buttonStyle(OkouButtonStyle(isPrimary: false))
        }
      }
      .padding(.horizontal, OkouSpace.lg)
    }
    .navigationTitle(computer.device.displayName)
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        Button(computerText("Computers")) {
          preview = nil
          previewState = ComputerFrame()
        }
      }
    }
  }
}
