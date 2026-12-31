import Foundation
import Testing

@testable import Okou

@MainActor
struct TemplateSlideRendererTests {
  @Test func scrollingDeckProvidesTheLastSlideInASupportedThemeAndStopsAtTheEnd() async throws {
    let deck = """
      <style>.slide { height: 100vh }</style>
      <section class="slide">Cover</section>
      <section class="slide">Forecast</section>
      <select id="swPal"><option>Warm Sand</option><option>Mint Tech</option></select>
      """
    try await withDeck(deck, ownTheme: "warm-sand") { renderer in
      let cover = try await renderer.picture(of: 0, theme: "warm-sand")
      let last = try await renderer.picture(of: 1, theme: "mint-tech")
      #expect(cover != nil)
      #expect(last != nil)
      let pastEnd = try await renderer.picture(of: 2, theme: "mint-tech")
      #expect(pastEnd == nil)
      await #expect(throws: URLError(.cannotParseResponse)) {
        try await renderer.picture(of: 0, theme: "no-such-theme")
      }
    }
  }

  @Test func advancingAKeyboardDeckMakesItsNextSlideAvailable() async throws {
    // This deck loads the final slide only when the reader reaches the second one.
    let deck = """
      <section class="slide">Cover</section>
      <section class="slide" hidden>Forecast</section>
      <script>
        let page = 0;
        addEventListener('keydown', event => {
          if (event.key === 'Home') page = 0;
          if (event.key === 'ArrowDown') page++;
          if (page === 1 && !document.getElementById('end')) {
            document.body.insertAdjacentHTML('beforeend', '<section id="end" class="slide">End</section>');
          }
          document.querySelectorAll('.slide').forEach((slide, i) => slide.hidden = i !== page);
        });
      </script>
      """
    try await withDeck(deck) { renderer in
      let second = try await renderer.picture(of: 1, theme: nil)
      let final = try await renderer.picture(of: 2, theme: nil)
      #expect(second != nil)
      #expect(final != nil)
    }
  }

  @Test func pageWithoutSlidesFails() async throws {
    try await withDeck("<p>Not found</p>") { renderer in
      await #expect(throws: URLError(.cannotParseResponse)) {
        try await renderer.picture(of: 1, theme: nil)
      }
    }
  }

  private func withDeck(
    _ body: String, ownTheme: String? = nil,
    check: @MainActor (TemplateSlideRenderer) async throws -> Void
  ) async throws {
    let file = FileManager.default.temporaryDirectory.appending(path: "\(UUID()).html")
    let page = "<!doctype html><meta charset=utf-8>\(body)"
    try page.write(to: file, atomically: true, encoding: .utf8)
    defer {
      do {
        try FileManager.default.removeItem(at: file)
      } catch {
        Issue.record(error)
      }
    }
    let renderer = TemplateSlideRenderer(url: file, ownTheme: ownTheme)
    defer { renderer.stop() }
    try await check(renderer)
  }
}
