import OkouCore
import SwiftUI

struct ClipboardPanel: View {
  let input: ComputerInput
  let name: String
  let board: ViewerPasteboard?
  @State private var outgoing = true
  @State private var preview: ViewerPasteboard.Preview?
  @State private var message: String?

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text("Clipboard").font(.headline)
      if let link = input.clipboard {
        if !input.controlling {
          Text("Take control to send or receive text and images. Copying to this Mac is manual.")
          Button("Take control") { input.control(true) }.buttonStyle(.borderedProminent)
        } else if link.status == .unavailable {
          Text("Clipboard unavailable. Check that the remote computer is unlocked.")
        } else if link.status == .connecting {
          ProgressView("Connecting clipboard…")
        } else {
          transfer(link)
        }
      } else {
        Text("Clipboard is not supported on this computer.")
      }
    }
    .fixedSize(horizontal: false, vertical: true).padding().frame(width: 332)
    .onChange(of: input.controlling) {
      preview = nil
      message = nil
    }
    .onChange(of: input.clipboard?.remote) { message = nil }
  }

  private func transfer(_ link: ViewerClipboard) -> some View {
    let item = outgoing ? preview?.item : link.remote
    return VStack(alignment: .leading, spacing: 12) {
      HStack {
        Text(outgoing ? "This Mac" : name).lineLimit(1)
        Spacer()
        Image(systemName: "arrow.right")
        Spacer()
        Text(outgoing ? name : "This Mac").lineLimit(1)
      }.fontWeight(.medium)
      Picker("Direction", selection: $outgoing) {
        Text("Send").tag(true)
        Text("Receive").tag(false)
      }.labelsHidden().pickerStyle(.segmented).disabled(!link.canTransfer)
        .onChange(of: outgoing) {
          message = nil
          preview = nil
        }
      if let item {
        switch item {
        case .text(let value):
          Text(verbatim: String(value.prefix(500))).lineLimit(5)
          Text("Text · \(value.utf8.count) bytes").font(.caption).foregroundStyle(.secondary)
        case .image(let data):
          if let image = ViewerPasteboard.thumbnail(data) {
            Image(nsImage: image).resizable().scaledToFit().frame(maxHeight: 144)
            Text("PNG · \(data.count) bytes").font(.caption).foregroundStyle(.secondary)
          } else {
            Text("Invalid PNG image.")
          }
        }
      } else {
        Text(
          outgoing
            ? "Copy text or an image on this Mac, then preview it here."
            : "Click the remote desktop, copy text or an image there, then reopen Clipboard."
        )
        .foregroundStyle(.secondary)
      }
      if let message {
        Text(message).font(.callout)
      } else if outgoing {
        switch link.status {
        case .sending: ProgressView("Sending…")
        case .sent: Label("Sent to remote clipboard", systemImage: "checkmark.circle")
        case .failed: Text("The remote computer couldn’t accept this item.")
        default: EmptyView()
        }
      }
      HStack {
        if outgoing {
          Button("Preview") {
            link.clearReceipt()
            preview = board?.preview()
            message =
              preview == nil ? "No new shareable item. Text up to 1 MB or PNG up to 16 MB." : nil
          }
        }
        Spacer()
        Button(outgoing ? "Send to remote" : "Copy to this Mac") {
          guard input.controlling, link.canTransfer, let item, let board else { return }
          if outgoing {
            guard let preview, board.isCurrent(preview) else {
              self.preview = nil
              message = "Clipboard changed. Preview the new copy first."
              return
            }
            message = nil
            self.preview = nil
            link.send(item)
          } else if link.remote == item {
            message = board.copy(item) ? "Copied to this Mac" : "Couldn’t copy this item."
          }
        }.buttonStyle(.borderedProminent).disabled(item == nil)
      }.disabled(!link.canTransfer)
    }
  }
}
