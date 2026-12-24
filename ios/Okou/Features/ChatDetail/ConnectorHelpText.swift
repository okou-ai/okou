import SwiftUI

/// Catalog instructions use inline Markdown with one step per line.
struct ConnectorHelpText: View {
  let source: String

  var body: some View {
    Text(content)
      .okouSectionNote()
      .tint(OkouColor.link)
      .textSelection(.enabled)
      .fixedSize(horizontal: false, vertical: true)
  }

  var content: AttributedString {
    guard
      let parsed = try? AttributedString(
        markdown: source, options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace))
    else { return AttributedString(source) }

    return parsed.transformingAttributes(\.link) { link in
      guard let url = link.value else { return }
      guard ["https", "http"].contains(url.scheme?.lowercased() ?? ""),
        url.host?.isEmpty == false, url.user == nil, url.password == nil
      else {
        link.value = nil
        return
      }
    }
  }
}
