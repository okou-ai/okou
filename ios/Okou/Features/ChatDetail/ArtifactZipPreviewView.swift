import ChatData
import ChatDomain
import QuickLook
import SwiftUI

struct ArtifactZipArchiveView: View {
  let archive: ArtifactZipArchive
  let markdown: MessageMarkdownCache
  let baseURL: URL
  @State private var query = ""

  var body: some View {
    if archive.entries.isEmpty {
      OkouEmptyState(
        "Empty archive", icon: "file-archive",
        description: Text("This ZIP archive does not contain previewable files."))
    } else {
      let files = archive.files(matching: query)
      List {
        Section {
          ForEach(files) { entry in
            if entry.isPreviewable {
              NavigationLink {
                ArtifactZipEntryDetailView(
                  archive: archive, entry: entry, markdown: markdown, baseURL: baseURL)
              } label: {
                entryRow(entry)
              }
            } else {
              entryRow(entry)
                .foregroundStyle(OkouColor.mutedForeground)
            }
          }
        } header: {
          Text("Files (\(files.count))", tableName: "ZipPreview").okouSectionHeader()
        }
      }
      .okouGroupedBackground()
      .scrollDismissesKeyboard(.immediately)
      .overlay {
        if files.isEmpty {
          OkouEmptyState("No results", icon: "search", description: Text("Try another search."))
        }
      }
      // Keep the filter in the list's layout so pushing an entry never hides the sheet toolbar.
      .safeAreaBar(edge: .top, spacing: 0) {
        OkouSearchBar {
          OkouSearchField(
            text: $query,
            prompt: LocalizedStringResource("Search files and folders", table: "ZipPreview"),
            placement: .inline)
        }
        .padding(.horizontal, OkouSpace.lg)
        .padding(.vertical, OkouSpace.sm)
      }
      .accessibilityIdentifier("artifact-zip-list")
    }
  }

  private func entryRow(_ entry: ArtifactZipEntry) -> some View {
    HStack(spacing: OkouSpace.md) {
      OkouIcon(symbol(for: entry.kind), size: OkouIconSize.standard)
        .foregroundStyle(OkouColor.mutedForeground)
        .frame(width: OkouControl.rowLeadingSlot)
        .accessibilityHidden(true)
      VStack(alignment: .leading, spacing: OkouSpace.two) {
        Text(verbatim: entry.path)
          .font(.okou(.body))
          .lineLimit(2)
        Text(
          ByteCountFormatter.string(fromByteCount: Int64(entry.uncompressedSize), countStyle: .file)
        )
        .font(.okou(.footnote))
        .foregroundStyle(OkouColor.mutedForeground)
      }
    }
    .padding(.vertical, OkouSpace.xs)
  }

  private func symbol(for kind: ChatArtifact.Kind) -> String {
    switch kind {
    case .image: "image"
    case .csv, .json: "table"
    case .markdown, .text, .pdf: "file-text"
    case .zip: "file-archive"
    default: "file"
    }
  }
}

private struct ArtifactZipEntryDetailView: View {
  let archive: ArtifactZipArchive
  let entry: ArtifactZipEntry
  let markdown: MessageMarkdownCache
  let baseURL: URL

  private enum Loaded {
    case text(ArtifactTextContent)
    case image(UIImage)
    case quickLook(ZipTemporaryEntryFile)
  }

  @State private var loaded: Loaded?
  @State private var error: String?

  var body: some View {
    Group {
      if let error {
        OkouEmptyState(
          "Unable to preview file", icon: "file-warning", description: Text(verbatim: error))
      } else if let loaded {
        switch loaded {
        case .text(let content):
          ArtifactZipEntryTextView(
            content: content, kind: entry.kind, markdown: markdown, baseURL: baseURL)
        case .image(let image):
          ScrollView([.horizontal, .vertical]) {
            Image(uiImage: image)
              .resizable()
              .scaledToFit()
              .frame(maxWidth: .infinity, maxHeight: .infinity)
              .padding(OkouSpace.md)
          }
          .background(OkouColor.background)
        case .quickLook(let file):
          ZipQuickLookPreview(file: file)
        }
      } else {
        OkouLoadingRow("Opening file…")
      }
    }
    .navigationTitle(entry.filename)
    .navigationBarTitleDisplayMode(.inline)
    .task(id: entry.path) {
      await loadEntry()
    }
  }

  private func loadEntry() async {
    loaded = nil
    error = nil
    do {
      let data = try await ArtifactZipReader.shared.extract(entry, from: archive)
      try Task.checkCancellation()
      switch entry.kind {
      case .markdown, .text, .json, .csv:
        let content = try await ArtifactTextReader.shared.read(data: data, kind: entry.kind)
        try Task.checkCancellation()
        loaded = .text(content)
      case .image:
        guard let image = UIImage(data: data) else { throw ArtifactZipError.invalidArchive }
        loaded = .image(image)
      case .pdf:
        let tempURL = FileManager.default.temporaryDirectory
          .appendingPathComponent(UUID().uuidString)
          .appendingPathExtension("pdf")
        try data.write(to: tempURL, options: .atomic)
        loaded = .quickLook(ZipTemporaryEntryFile(url: tempURL))
      default:
        throw ArtifactZipError.unsupportedCompression
      }
    } catch is CancellationError {
    } catch {
      self.error = error.localizedDescription
    }
  }
}

private struct ArtifactZipEntryTextView: View {
  let content: ArtifactTextContent
  let kind: ChatArtifact.Kind
  let markdown: MessageMarkdownCache
  let baseURL: URL

  var body: some View {
    if let rows = content.rows {
      ScrollView([.horizontal, .vertical]) {
        LazyVStack(alignment: .leading, spacing: 0) {
          ForEach(Array(rows.enumerated()), id: \.offset) { index, row in
            HStack(alignment: .top, spacing: 0) {
              ForEach(Array(row.enumerated()), id: \.offset) { _, cell in
                Text(verbatim: cell)
                  .font(index == 0 ? .subheadline.weight(.semibold) : .subheadline)
                  .textSelection(.enabled)
                  .frame(width: 180, alignment: .leading)
                  .padding(OkouSpace.md)
              }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(index.isMultiple(of: 2) ? OkouColor.stateHover : Color.clear)
          }
        }
        .padding(OkouSpace.lg)
      }
    } else {
      ScrollView(kind == .markdown ? .vertical : [.horizontal, .vertical]) {
        if kind == .markdown {
          MessageBodyView(text: content.text, baseURL: baseURL, markdown: markdown)
            .padding(OkouSpace.xl)
        } else {
          Text(verbatim: content.text)
            .font(.okou(.body, design: .monospaced))
            .textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(OkouSpace.xl)
        }
      }
    }
  }
}

private final class ZipTemporaryEntryFile: @unchecked Sendable {
  let url: URL
  init(url: URL) { self.url = url }
  deinit { try? FileManager.default.removeItem(at: url) }
}

private struct ZipQuickLookPreview: UIViewControllerRepresentable {
  let file: ZipTemporaryEntryFile

  func makeCoordinator() -> Coordinator { Coordinator(file: file) }

  func makeUIViewController(context: Context) -> QLPreviewController {
    let controller = QLPreviewController()
    controller.dataSource = context.coordinator
    return controller
  }

  func updateUIViewController(_ controller: QLPreviewController, context: Context) {
    if context.coordinator.file.url != file.url {
      context.coordinator.file = file
      controller.reloadData()
    }
  }

  final class Coordinator: NSObject, QLPreviewControllerDataSource {
    var file: ZipTemporaryEntryFile
    init(file: ZipTemporaryEntryFile) { self.file = file }
    func numberOfPreviewItems(in controller: QLPreviewController) -> Int { 1 }
    func previewController(_ controller: QLPreviewController, previewItemAt index: Int)
      -> any QLPreviewItem
    {
      file.url as NSURL
    }
  }
}
