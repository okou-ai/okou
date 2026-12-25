import OkouCore
import SwiftUI

enum ViewerPanel {
  case shortcuts, clipboard, display
}

struct ViewerToolbar<Navigation: View, Panel: View>: View {
  let input: ComputerInput?
  let paused: Bool
  let fullScreen: Bool
  let canPan: Bool
  @Binding var hand: Bool
  let focus: () -> Void
  let toggleFullScreen: () -> Void
  let disconnect: () -> Void
  @ViewBuilder let navigation: () -> Navigation
  @ViewBuilder let panel: (ViewerPanel) -> Panel

  var body: some View {
    ViewThatFits(in: .horizontal) {
      row(stacked: false)
      row(stacked: true)
      VStack(spacing: 6) {
        HStack {
          navigation()
          Spacer(minLength: 8)
          controls
        }
        Divider()
        tools(stacked: true)
      }.padding(.vertical, 8)
    }
    .buttonStyle(.plain)
    .padding(.horizontal, 14)
    .frame(minHeight: fullScreen ? 46 : 56)
  }

  private func row(stacked: Bool) -> some View {
    HStack(spacing: stacked ? 8 : 12) {
      navigation()
      Divider().frame(height: 18)
      controls
      Spacer(minLength: 0)
      tools(stacked: stacked)
    }
  }

  @ViewBuilder private var controls: some View {
    if let input, input.hasVideo {
      HStack(spacing: 8) {
        if input.controlling {
          HStack(spacing: 5) {
            Circle().fill(paused ? Color.orange : .green).frame(width: 7, height: 7)
            Text(paused ? "Paused" : "In control")
          }
          Button {
            input.control(false)
          } label: {
            Text("Stop control").fontWeight(.semibold)
              .padding(.horizontal, 10).frame(height: 31)
              .background(.primary.opacity(0.06), in: RoundedRectangle(cornerRadius: 8))
              .overlay { RoundedRectangle(cornerRadius: 8).strokeBorder(.quaternary) }
          }.help("Release input and keep watching the desktop")
        } else {
          Label("View only", systemImage: "eye").foregroundStyle(.secondary)
          Button {
            input.control(true)
            focus()
          } label: {
            HStack(spacing: 5) {
              Image(systemName: "cursorarrow")
              Text("Take control").fontWeight(.semibold)
            }
            .padding(.horizontal, 10).frame(height: 31)
            .foregroundStyle(Color(nsColor: .windowBackgroundColor))
            .background(.primary, in: RoundedRectangle(cornerRadius: 8))
          }.accessibilityLabel("Take control")
        }
      }.font(.callout).fixedSize()
    } else {
      Text(input?.displays?.active == 0 ? "Display unavailable" : "Connecting…")
        .font(.callout).foregroundStyle(.secondary).fixedSize()
    }
  }

  private func tools(stacked: Bool) -> some View {
    HStack(spacing: stacked ? 2 : 4) {
      ToolButton("Shortcuts", icon: "keyboard", stacked: stacked) { panel(.shortcuts) }
      ToolButton("Clipboard", icon: "clipboard", stacked: stacked) { panel(.clipboard) }
        .disabled(input?.hasVideo != true)
      ToolButton("Display", icon: "display", stacked: stacked) { panel(.display) }
        .overlay(alignment: .topTrailing) {
          if input?.privacyScreen?.enabled == true {
            Circle().fill(.green).frame(width: 7, height: 7)
              .allowsHitTesting(false).accessibilityHidden(true)
          }
        }
      if input?.controlling == true && (canPan || hand) {
        Button {
          hand.toggle()
          if !hand { focus() }
        } label: {
          ToolLabel(
            title: hand ? "Resume" : "Pan", icon: hand ? "hand.raised.fill" : "hand.raised",
            stacked: stacked)
        }.help(hand ? "Resume input" : "Pan without sending input")
      }
      Button(action: toggleFullScreen) {
        ToolLabel(
          title: fullScreen ? "Exit full screen" : "Full screen",
          icon: fullScreen
            ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right",
          stacked: stacked)
      }
      Divider().frame(height: 18).padding(.horizontal, 3)
      Button(action: disconnect) {
        ToolLabel(title: "Disconnect", icon: "rectangle.portrait.and.arrow.right", stacked: stacked)
      }
    }.fixedSize()
  }
}

private struct ToolButton<Panel: View>: View {
  let title: String
  let icon: String
  let stacked: Bool
  let panel: () -> Panel
  @State private var presented = false

  init(_ title: String, icon: String, stacked: Bool, @ViewBuilder panel: @escaping () -> Panel) {
    self.title = title
    self.icon = icon
    self.stacked = stacked
    self.panel = panel
  }

  var body: some View {
    Button {
      presented.toggle()
    } label: {
      ToolLabel(title: title, icon: icon, stacked: stacked)
        .background(.primary.opacity(presented ? 0.08 : 0), in: RoundedRectangle(cornerRadius: 6))
    }
    .popover(isPresented: $presented, content: panel)
  }
}

private struct ToolLabel: View {
  let title: String
  let icon: String
  let stacked: Bool
  @State private var hovering = false

  var body: some View {
    let layout = stacked ? AnyLayout(VStackLayout(spacing: 3)) : AnyLayout(HStackLayout(spacing: 5))
    layout {
      Image(systemName: icon).font(.system(size: 13)).frame(width: 16, height: 16)
        .overlay(alignment: .topTrailing) {
          if icon == "display" {
            Image(systemName: "gearshape.fill").font(.system(size: 9))
              .background(.background, in: Circle()).offset(x: 2, y: -2)
          }
        }
        .accessibilityHidden(true)
      Text(title).font(stacked ? .caption : .callout)
    }
    .padding(.horizontal, stacked ? 4 : 6).frame(height: stacked ? 42 : 32)
    .background(.primary.opacity(hovering ? 0.07 : 0), in: RoundedRectangle(cornerRadius: 6))
    .contentShape(Rectangle()).onHover { hovering = $0 }
  }
}
