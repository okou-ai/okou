import CCStateSwiftUI
import SwiftUI
import XCTest

@testable import Okou

/// A single production message with the system URL opener captured at its boundary.
@MainActor
final class MessageBodyInteraction {
  private var window: UIWindow?
  private(set) var openedURLs: [URL] = []

  private init() {}

  static func present(
    _ text: String, conversation: ConversationStore, webURL: URL,
    action: MessageActionContext? = nil, stacksImages: Bool = false, loadsActions: Bool = false
  ) async throws -> MessageBodyInteraction {
    let artifacts = stacksImages ? conversation.artifacts : nil
    let context = MessageRenderPlan.Context(
      webURL: webURL, action: action, permissionMember: nil, artifacts: artifacts,
      stacksImages: stacksImages)
    let prepared = await conversation.messageMarkdown.renderPlan(for: text, context: context)
    _ = try XCTUnwrap(prepared)
    let message = MessageBodyInteraction()
    let host = UIHostingController(
      rootView: StoreProvider(conversation.graph) {
        MessageBodyView(
          text: text, baseURL: webURL, markdown: conversation.messageMarkdown,
          actionContext: action,
          connectorActions: action == nil ? nil : conversation.connectorActions,
          approvals: conversation.approvals, artifacts: artifacts, stacksImages: stacksImages,
          loadsActions: loadsActions)
      }
      .environment(
        \.openURL,
        OpenURLAction { [weak message] url in
          message?.openedURLs.append(url)
          return .handled
        }))
    message.window = try await mountNativeHost(host)
    return message
  }

  func close() {
    if let window { unmount(window) }
    window = nil
  }

  /// Use UIKit's accessibility container contract, including virtual SwiftUI elements.
  var elements: [NSObject] {
    var seen = Set<ObjectIdentifier>()
    var result: [NSObject] = []
    func visit(_ item: NSObject) {
      guard seen.insert(ObjectIdentifier(item)).inserted, !item.accessibilityElementsHidden else {
        return
      }
      if item.isAccessibilityElement { result.append(item) }
      if let children = item.accessibilityElements as? [NSObject] {
        children.forEach(visit)
      } else {
        let count = item.accessibilityElementCount()
        if count > 0, count != NSNotFound {
          for index in 0..<count {
            if let child = item.accessibilityElement(at: index) as? NSObject { visit(child) }
          }
        }
      }
      if let view = item as? UIView { view.subviews.forEach(visit) }
    }
    if let view = window?.rootViewController?.view { visit(view) }
    return result
  }

  func links(titled titles: Set<String>) -> [NSObject] {
    elements.filter {
      $0.accessibilityTraits.contains(.link) && titles.contains($0.accessibilityLabel ?? "")
    }
  }

  var labels: [String] { elements.compactMap(\.accessibilityLabel) }

  func openLinks(titled titles: Set<String>, file: StaticString = #filePath, line: UInt = #line)
    -> [URL]
  {
    for link in links(titled: titles) {
      XCTAssertTrue(link.accessibilityActivate(), file: file, line: line)
    }
    return openedURLs
  }
}
