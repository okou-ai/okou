import SwiftUI

struct SharedAttachmentBanner: View {
  @Binding var sharedFiles: [URL]
  let attachments: AttachmentDraftStore

  var body: some View {
    if let file = sharedFiles.first {
      OkouBanner(Text("Shared on this device: \(file.lastPathComponent)"), icon: "paperclip") {
        Button("Add") {
          sharedFiles.removeAll { $0 == file }
          attachments.importFiles([file], fromInbox: ShareInbox.device)
        }
        Button("Discard", role: .destructive) {
          do {
            try ShareInbox.device?.discard(file)
            sharedFiles.removeAll { $0 == file }
          } catch { attachments.error = error.localizedDescription }
        }
      }
    }
  }
}
