import Foundation
import Testing
import UIKit

@testable import Okou

/// The renderer reads decks it does not own, so these hold what it relies on in them: `.slide`
/// elements, a scrolling deck or one turned with the arrow keys, and `#swPal` for the colours.
@MainActor
struct TemplateSlideRendererTests {
  @Test func scrollingDeckGivesEverySlideInItsOwnAndAnotherTheme() async throws {
    let renderer = try renderer(
      """
      <style>.deck { height: 100vh; overflow-y: scroll; scroll-snap-type: y mandatory }
      .slide { height: 100vh; scroll-snap-align: start; background: var(--ground) }</style>
      <div class="deck">
        <div class="slide" style="--ground: #ff0000"></div>
        <div class="slide" style="--ground: var(--accent)"></div>
      </div>
      <select id="swPal"><option value="1">Warm Sand</option><option value="2">Mint Tech</option>
      </select>
      <script>
        const paint = value => document.documentElement.style.setProperty(
          '--accent', value === '2' ? '#00ff00' : '#0000ff');
        paint('1');
        document.getElementById('swPal').onchange = event => paint(event.target.value);
      </script>
      """, ownTheme: "warm-sand")
    defer { renderer.stop() }

    #expect(try await color(of: 0, theme: "warm-sand", renderer) == [255, 0, 0])
    #expect(try await color(of: 1, theme: "warm-sand", renderer) == [0, 0, 255])
    #expect(try await renderer.picture(of: 2, theme: "warm-sand")?.image == nil)
    #expect(try await color(of: 1, theme: "mint-tech", renderer) == [0, 255, 0])
    #expect(try await color(of: 1, theme: "warm-sand", renderer) == [0, 0, 255])
    await #expect(throws: URLError.self) {
      try await renderer.picture(of: 0, theme: "no-such-theme")
    }
  }

  @Test func deckShowingOneSlideAtATimeIsTurnedWithTheArrowKeys() async throws {
    let renderer = try renderer(
      """
      <style>main { height: 100vh; overflow-y: scroll; scroll-snap-type: y mandatory }
      .slide { height: 100vh; scroll-snap-align: start }</style>
      <main>
        <section class="slide" style="background: #ff0000"></section>
        <section class="slide" style="background: #00ff00" hidden></section>
        <section class="slide" style="background: #0000ff" hidden></section>
      </main>
      <script>
        let page = 0;
        addEventListener('keydown', event => {
          page = event.key === 'Home' ? 0 : event.key === 'ArrowDown' ? page + 1 : page;
          document.querySelectorAll('.slide').forEach((item, index) => item.hidden = index !== page);
        });
      </script>
      """)
    defer { renderer.stop() }

    #expect(try await color(of: 2, theme: nil, renderer) == [0, 0, 255])
    #expect(try await color(of: 1, theme: nil, renderer) == [0, 255, 0])
    #expect(try await renderer.picture(of: 3, theme: nil)?.image == nil)
  }

  /// A third line would push the red floor off the slide.
  @Test func prettyTextKeepsTheLinesItWasGiven() async throws {
    let renderer = try renderer(
      """
      <style>.slide { height: 100vh; overflow: hidden; background: #0000ff; text-wrap: pretty }
      p { width: max-content; margin: 0; font: 46px/1000px sans-serif }
      .floor { height: 100vh; margin-top: -2000px; background: #ff0000 }</style>
      <div class="slide">
        <p>Wait — why does<br>the apple fall?</p>
        <div class="floor"></div>
      </div>
      """)
    defer { renderer.stop() }
    #expect(try await color(of: 0, theme: nil, renderer) == [255, 0, 0])
  }

  @Test func pageWithoutSlidesFails() async throws {
    let renderer = try renderer("<p>Not found</p>")
    defer { renderer.stop() }
    // A deck whose cover the catalogue has is asked for its second slide first.
    await #expect(throws: URLError.self) { try await renderer.picture(of: 1, theme: nil) }
  }

  private func renderer(_ body: String, ownTheme: String? = nil) throws -> TemplateSlideRenderer {
    let file = FileManager.default.temporaryDirectory.appending(path: "\(UUID()).html")
    let page = "<!doctype html><meta charset=utf-8><style>body { margin: 0 }</style>\(body)"
    try page.write(to: file, atomically: true, encoding: .utf8)
    return TemplateSlideRenderer(url: file, ownTheme: ownTheme)
  }

  /// The colour in the middle of a slide.
  private func color(
    of index: Int, theme: String?, _ renderer: TemplateSlideRenderer
  ) async throws -> [Int] {
    let picture = try #require(try await renderer.picture(of: index, theme: theme))
    let image = try #require(picture.image.cgImage)
    #expect(image.height == image.width * 9 / 16)
    let space = try #require(CGColorSpace(name: CGColorSpace.sRGB))
    let context = try #require(
      CGContext(
        data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4, space: space,
        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
    context.draw(image, in: CGRect(x: 0, y: 0, width: 1, height: 1))
    let pixel = try #require(context.data).bindMemory(to: UInt8.self, capacity: 3)
    // A picture kept compressed comes back a shade off.
    return (0..<3).map { Int((Double(pixel[$0]) / 255).rounded()) * 255 }
  }
}
