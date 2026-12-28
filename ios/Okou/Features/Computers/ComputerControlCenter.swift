import SwiftUI

struct ComputerControlCenter: View {
  enum Page {
    case home, network, zoom, clipboard
    case quality(DesktopQuality)

    var title: String {
      switch self {
      case .home: computerText("Control Center")
      case .network: computerText("Connection quality")
      case .zoom: computerText("Zoom controls")
      case .clipboard: computerText("Clipboard")
      case .quality: computerText("Change quality")
      }
    }
  }

  let stream: ComputerStream
  let close: () -> Void
  let shortcuts: () -> Void
  let reconnect: (DesktopQuality) -> Void
  @State private var page = Page.home

  var body: some View {
    VStack(spacing: OkouSpace.xs) {
      HStack(spacing: OkouSpace.xs) {
        if case .home = page {
          Text(page.title).font(.okou(.headline)).padding(.leading, OkouSpace.xs)
        } else {
          Button {
            page = .home
          } label: {
            OkouIcon("chevron-left", size: OkouIconSize.standard)
              .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
          }
          .accessibilityLabel(computerText("Control Center"))
          Text(page.title).font(.okou(.headline))
        }
        Spacer(minLength: 0)
        Button(action: close) {
          OkouIcon("x", size: OkouIconSize.inline)
            .frame(width: OkouSpace.xxxl, height: OkouSpace.xxxl)
            .background(OkouColor.nestedFill, in: Circle())
            .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
        }
        .accessibilityLabel(computerText("Close"))
        .accessibilityIdentifier("computer-close-controls")
      }
      .okouPlainButtonStyle(.circle)
      ScrollView {
        switch page {
        case .home: home
        case .network: DesktopSignal(performance: stream.performance, detailed: true)
        case .zoom: zoom
        case .clipboard: ComputerClipboardPanel(stream: stream)
        case .quality(let next): confirm(next)
        }
      }
      .scrollBounceBehavior(.basedOnSize)
    }
    .font(.okou(.subheadline))
    .okouPlainButtonStyle()
    .padding(.horizontal, OkouSpace.md)
    .padding(.bottom, OkouSpace.md)
    .padding(.top, OkouSpace.xs)
    .background(.regularMaterial, in: RoundedRectangle(cornerRadius: OkouRadius.card))
    .overlay {
      RoundedRectangle(cornerRadius: OkouRadius.card)
        .strokeBorder(OkouColor.border, lineWidth: OkouSpace.hairline)
        .allowsHitTesting(false)
    }
    .accessibilityAddTraits(.isModal)
  }

  private var changingDisplay: Bool {
    guard let desktop = stream.desktop, let privacy = desktop.privacy else { return false }
    return desktop.awaitingSelection || privacy.pending != nil || !stream.hasVideo
  }

  private var home: some View {
    VStack(alignment: .leading, spacing: OkouSpace.sm) {
      if stream.selection.computer.isMac {
        HStack(spacing: OkouSpace.sm) {
          windowButton(.allWindows, "panels-top-left", computerText("All windows"))
            .accessibilityIdentifier("computer-all-windows")
          windowButton(.showDesktop, "monitor", computerText("Show desktop"))
            .accessibilityIdentifier("computer-show-desktop")
        }
        .disabled(!stream.hasVideo || !stream.frame.canType)
      }
      Button {
        page = .network
      } label: {
        DesktopSignal(performance: stream.performance, detailed: false)
          .padding(.horizontal, OkouSpace.md)
          .padding(.vertical, OkouSpace.sm)
          .background(OkouColor.nestedFill, in: RoundedRectangle(cornerRadius: OkouRadius.control))
      }
      .accessibilityIdentifier("computer-signal")
      if let catalog = stream.displays, !catalog.displays.isEmpty {
        if !stream.selection.computer.isMac { title("monitor", computerText("Displays")) }
        monitors(catalog).disabled(stream.desktop?.privacy?.pending != nil)
      }
      if !stream.selection.computer.isMac { title("sliders-horizontal", computerText("Quality")) }
      Picker(
        computerText("Quality"),
        selection: Binding(
          get: { stream.quality },
          set: { if $0 != stream.quality { page = .quality($0) } }
        )
      ) {
        ForEach(DesktopQuality.allCases, id: \.self) { quality in
          Text(verbatim: "\(quality.height)p").tag(quality)
        }
      }
      .pickerStyle(.segmented)
      .accessibilityIdentifier("computer-quality")
      .disabled(changingDisplay)
      if let desktop = stream.desktop, let privacy = desktop.privacy {
        ComputerPrivacyControls(privacy: privacy) { style in
          guard stream.acceptsInput else { return }
          desktop.setPrivacyScreen(style)
        }
        .disabled(desktop.awaitingSelection)
      }
      HStack(spacing: OkouSpace.sm) {
        Button {
          page = .zoom
        } label: {
          toolLabel("plus.magnifyingglass", computerText("Zoom controls"))
        }
        .disabled(!stream.hasVideo)
        Button(action: shortcuts) {
          toolLabel("command", computerText("Shortcuts"))
        }
        .disabled(!stream.hasVideo || !stream.frame.canType)
        Button {
          page = .clipboard
        } label: {
          toolLabel("clipboard", computerText("Clipboard"))
        }
        .disabled(!stream.hasVideo)
      }
      .padding(.top, OkouSpace.xs)
    }
  }

  private func windowButton(
    _ action: ComputerDesktopInput.WindowAction, _ icon: String, _ title: String
  ) -> some View {
    Button {
      guard stream.acceptsInput, stream.hasVideo, stream.frame.canType,
        let desktop = stream.desktop, desktop.controlling
      else { return }
      desktop.windowAction(action)
      close()
    } label: {
      HStack(spacing: OkouSpace.six) {
        OkouIcon(icon, size: OkouIconSize.inline).foregroundStyle(OkouColor.primary)
        Text(title).font(.okou(.footnote).weight(.semibold))
      }
      .frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget)
      .background(OkouColor.nestedFill, in: RoundedRectangle(cornerRadius: OkouRadius.control))
    }
  }

  private func title(_ icon: String, _ text: String) -> some View {
    HStack(spacing: OkouSpace.six) {
      OkouIcon(icon, size: OkouIconSize.inline)
      Text(text).font(.okou(.caption).weight(.medium))
    }
    .foregroundStyle(OkouColor.mutedForeground)
  }

  private func monitors(_ catalog: ComputerDisplays) -> some View {
    ScrollView(.horizontal, showsIndicators: false) {
      HStack(spacing: OkouSpace.sm) {
        ForEach(catalog.displays) { display in
          let selected = display.id == stream.selectedDisplay?.id
          Button {
            stream.selectDisplay(display.id)
          } label: {
            HStack(spacing: OkouSpace.six) {
              OkouIcon("monitor", size: OkouIconSize.standard)
                .foregroundStyle(selected ? OkouColor.primary : OkouColor.mutedForeground)
              VStack(alignment: .leading, spacing: OkouSpace.two) {
                Text(
                  display.primary
                    ? computerText("Primary") : computerText("Display") + " \(display.id)"
                )
                .font(.okou(.subheadline).weight(.medium))
                Text(verbatim: "\(display.width) × \(display.height)")
                  .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
              }
            }
            .padding(.vertical, OkouSpace.xs)
            .frame(minHeight: OkouControl.minimumTarget)
            .containerRelativeFrame(
              .horizontal, count: catalog.displays.count == 1 ? 1 : 2,
              spacing: OkouSpace.sm
            )
            .background(
              OkouColor.nestedFill, in: RoundedRectangle(cornerRadius: OkouRadius.control)
            )
            .overlay {
              if selected {
                RoundedRectangle(cornerRadius: OkouRadius.control)
                  .strokeBorder(OkouColor.primary, lineWidth: OkouSpace.one)
              }
            }
          }
          .accessibilityAddTraits(selected ? .isSelected : [])
          .accessibilityIdentifier("computer-display-\(display.id)")
        }
      }
    }
    .scrollBounceBehavior(.basedOnSize, axes: .horizontal)
  }

  private func toolLabel(_ symbol: String, _ name: String) -> some View {
    VStack(spacing: OkouSpace.xs) {
      Image(systemName: symbol).font(.okou(.headline))
      Text(name).font(.okou(.caption))
    }
    .frame(maxWidth: .infinity, minHeight: OkouControl.largeHeight)
    .background(OkouColor.nestedFill, in: RoundedRectangle(cornerRadius: OkouRadius.control))
  }

  private func confirm(_ next: DesktopQuality) -> some View {
    VStack(spacing: OkouSpace.lg) {
      Text(verbatim: "\(stream.quality.height)p  →  \(next.height)p")
        .font(.okou(.title3).weight(.semibold))
      if stream.desktop?.privacy != nil {
        Text(computerText("Changing quality keeps the connection open and returns to view only."))
          .foregroundStyle(OkouColor.mutedForeground)
        Button(computerText("Change quality")) {
          stream.changeQuality(next)
          page = .home
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true))
        .disabled(changingDisplay)
      } else {
        Text(
          computerText(
            "Changing quality reconnects in view-only mode. You can take control again afterward.")
        )
        .foregroundStyle(OkouColor.mutedForeground)
        Button(computerText("Change quality and reconnect")) { reconnect(next) }
          .buttonStyle(OkouButtonStyle(isPrimary: true))
      }
      Button("Cancel") { page = .home }
        .frame(minHeight: OkouControl.minimumTarget)
    }
    .padding(.top, OkouSpace.md)
  }

  private var zoom: some View {
    VStack(spacing: OkouSpace.md) {
      HStack {
        zoomStep("minus", computerText("Zoom out"), -0.25)
        Spacer()
        Text(verbatim: "\(Int((stream.scale * 100).rounded()))%")
          .font(.okou(.title3).weight(.semibold)).monospacedDigit()
        Spacer()
        zoomStep("plus", computerText("Zoom in"), 0.25)
      }
      Slider(
        value: Binding(get: { stream.scale }, set: { stream.viewport?.zoom(to: $0) }),
        in: 1...4, step: 0.05
      )
      .tint(OkouColor.primary)
      .accessibilityLabel(computerText("Zoom controls"))
      HStack {
        ForEach(1...3, id: \.self) { scale in
          Button {
            stream.viewport?.zoom(to: CGFloat(scale))
          } label: {
            Text(scale == 1 ? computerText("Fit") : "\(scale * 100)%")
              .frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget)
              .background(
                OkouColor.nestedFill, in: RoundedRectangle(cornerRadius: OkouRadius.control))
          }
        }
      }
      Text(
        computerText(
          "When zoomed in, drag the mini map to move the view without moving the pointer.")
      )
      .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
      if stream.frame.canType {
        Button(computerText("Pan desktop")) {
          stream.viewport?.togglePanning()
          close()
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true))
      }
    }
    .disabled(!stream.hasVideo)
  }

  private func zoomStep(_ symbol: String, _ label: String, _ step: CGFloat) -> some View {
    Button {
      stream.viewport?.zoom(to: stream.scale + step)
    } label: {
      OkouIcon(symbol, size: OkouIconSize.standard)
        .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
    }
    .accessibilityLabel(label)
  }
}
