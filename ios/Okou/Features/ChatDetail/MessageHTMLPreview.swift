import SwiftUI
import Textual
import WebKit

/// One size per fence in the bounded Markdown plan. No WebKit objects survive reuse.
@MainActor
final class MessageHTMLPreviewSize {
  var measured: CGSize?

  nonisolated init() {}
}

/// The first proposal arrives before onGeometryChange. Reserve the same height in
/// the offscreen measurement host and the visible row, including on a warm reopen.
private struct MessageHTMLLayout: Layout {
  let measured: CGSize?

  func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
    let width = proposal.replacingUnspecifiedDimensions().width
    guard width.isFinite else { return measured ?? .zero }
    if let measured, measured.width == width { return measured }
    return CGSize(width: width, height: 96)
  }

  func placeSubviews(
    in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()
  ) {
    subviews.first?.place(at: bounds.origin, proposal: ProposedViewSize(bounds.size))
  }
}

struct MessageHTMLPlaceholder: View {
  var measured: CGSize?

  var body: some View {
    MessageHTMLLayout(measured: measured) {
      RoundedRectangle(cornerRadius: OkouRadius.control)
        .fill(OkouColor.stateHover)
    }
    .frame(maxWidth: .infinity)
    .accessibilityHidden(true)
  }
}

/// Only mounted, closed fences reach WebKit. Always verify the reserved size on render.
struct MessageHTMLPreview: View {
  let code: String
  let original: AttributedString
  let artifacts: MessageArtifactStore?
  let size: MessageHTMLPreviewSize
  let loadsContent: Bool
  @State private var width: CGFloat = 0
  @State private var rendered: CGSize?
  @State private var failed = false

  var body: some View {
    if failed {
      StructuredText(code, parser: PreparedMessageParser(content: original))
    } else {
      MessageHTMLPlaceholder(measured: rendered ?? size.measured)
        .overlay {
          if loadsContent, width > 0 {
            let requestedWidth = width
            StaticMessageDocument(code: code, artifacts: artifacts) { height in
              didMeasure(height, at: requestedWidth)
            }
            .id(requestedWidth)
            .allowsHitTesting(false)
            .opacity(rendered?.width == width ? 1 : 0)
          }
        }
        .onGeometryChange(for: CGFloat.self) {
          $0.size.width
        } action: {
          width = $0
        }
        .preference(
          key: MessagePreparationPending.self, value: loadsContent && rendered?.width != width)
    }
  }

  private func didMeasure(_ height: CGFloat?, at requestedWidth: CGFloat) {
    guard width == requestedWidth else { return }
    guard let height else {
      failed = true
      return
    }
    let measurement = CGSize(width: requestedWidth, height: height)
    size.measured = measurement
    rendered = measurement
  }
}

private struct StaticMessageDocument: UIViewRepresentable {
  let code: String
  let artifacts: MessageArtifactStore?
  let complete: @MainActor (CGFloat?) -> Void

  func makeCoordinator() -> Coordinator { Coordinator(document: self) }

  func makeUIView(context: Context) -> WKWebView {
    let configuration = WKWebViewConfiguration()
    configuration.websiteDataStore = .nonPersistent()
    configuration.defaultWebpagePreferences.allowsContentJavaScript = false
    let view = WKWebView(frame: .zero, configuration: configuration)
    view.scrollView.isScrollEnabled = false
    view.navigationDelegate = context.coordinator
    view.loadHTMLString(Self.shell, baseURL: nil)
    return view
  }

  func updateUIView(_ view: WKWebView, context: Context) {}

  static func dismantleUIView(_ view: WKWebView, coordinator: Coordinator) {
    coordinator.close()
    view.navigationDelegate = nil
    view.stopLoading()
  }

  private static let shell = """
    <!doctype html><html><head><meta charset="utf-8">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'">
    <meta name="viewport" content="width=device-width,initial-scale=1">
    <style>
      html,body{margin:0;padding:0}body{font:16px/1.6 system-ui;background:white;color:black}
      main{display:flow-root;overflow-wrap:anywhere}img,svg{max-width:100%}
      *{box-sizing:border-box;animation:none!important;transition:none!important}
    </style></head><body><main></main></body></html>
    """

  // Only these two app-owned functions run, in WebKit's isolated client world. The message is
  // passed as data into an inert template, never interpolated into a script or a navigation.
  private static let prepare = """
    const template = document.createElement('template');
    template.innerHTML = source;
    const content = template.content;
    const forbidden = 'script,iframe,frame,object,embed,form,input,button,select,textarea,link,meta,base,foreignObject,animate,animateMotion,animateTransform,set,audio,video,source,track,template';
    content.querySelectorAll(forbidden).forEach(node => node.remove());
    const refs = [];
    for (const node of content.querySelectorAll('*')) {
      const image = node.localName === 'img' || node.localName === 'image';
      for (const attr of [...node.attributes]) {
        const name = attr.localName.toLowerCase();
        if (name.startsWith('on') || ['srcset','ping','autofocus','contenteditable','is','target','download'].includes(name)) {
          node.removeAttributeNode(attr);
        } else if (name === 'src' || name === 'href') {
          if (name === 'href' && node.localName !== 'a' && attr.value.startsWith('#')) continue;
          if (image && attr.value.startsWith('data:image/')) continue;
          if (image) refs.push([attr, attr.value]);
          else node.removeAttributeNode(attr);
        }
      }
    }
    globalThis.okouPreview = {content, refs};
    return [...new Set(refs.map(pair => pair[1]))];
    """

  private static let render = """
    const {content, refs} = globalThis.okouPreview;
    delete globalThis.okouPreview;
    for (const [attr, url] of refs) attr.value = images[url];
    const root = document.body.firstElementChild;
    root.replaceChildren(content);
    await Promise.all([...root.querySelectorAll('img')].map(image => image.decode()));
    return Math.ceil(Math.max(root.getBoundingClientRect().height, root.scrollHeight));
    """

  @MainActor
  final class Coordinator: NSObject, WKNavigationDelegate {
    private var document: StaticMessageDocument?
    private var imageTask: Task<Void, Never>?

    init(document: StaticMessageDocument) { self.document = document }

    func close() {
      document = nil
      imageTask?.cancel()
      imageTask = nil
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async
      -> WKNavigationActionPolicy
    {
      action.navigationType == .other && action.request.url?.absoluteString == "about:blank"
        ? .allow : .cancel
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
      guard let document else { return }
      webView.callAsyncJavaScript(
        StaticMessageDocument.prepare, arguments: ["source": document.code],
        in: nil, in: .defaultClient
      ) { [weak self, weak webView] result in
        guard let self, let webView, self.document != nil else { return }
        guard case .success(let value) = result, let urls = value as? [String] else {
          document.complete(nil)
          return
        }
        imageTask?.cancel()
        imageTask = Task { [weak self, weak webView] in
          do {
            var images: [String: String] = [:]
            for url in urls {
              guard let store = document.artifacts, let resource = store.resource(url) else {
                throw URLError(.unsupportedURL)
              }
              switch resource.source {
              case .file, .reference: break
              default: throw URLError(.unsupportedURL)
              }
              let metadata = try await store.reads.prepareMetadata(resource)
              try Task.checkCancellation()
              guard metadata.kind == .image else { throw URLError(.cannotDecodeContentData) }
              let card = try await store.card(resource, thumbnail: true)
              try Task.checkCancellation()
              guard let bytes = card.thumbnail else { throw URLError(.cannotDecodeContentData) }
              images[url] = "data:image/png;base64," + bytes.base64EncodedString()
            }
            guard let webView, !Task.isCancelled else { return }
            self?.render(webView, images: images)
          } catch {
            if !Task.isCancelled { self?.document?.complete(nil) }
          }
        }
      }
    }

    private func render(_ webView: WKWebView, images: [String: String]) {
      webView.callAsyncJavaScript(
        StaticMessageDocument.render, arguments: ["images": images], in: nil, in: .defaultClient
      ) { [weak self] result in
        guard case .success(let value) = result, let number = value as? NSNumber,
          (1...16_000).contains(number.intValue)
        else {
          self?.document?.complete(nil)
          return
        }
        self?.document?.complete(CGFloat(number.doubleValue))
      }
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
      document?.complete(nil)
    }

    func webView(
      _ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!,
      withError error: Error
    ) {
      document?.complete(nil)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { document?.complete(nil) }
  }
}
