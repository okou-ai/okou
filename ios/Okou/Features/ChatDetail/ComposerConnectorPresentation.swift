import SwiftUI

extension View {
  @ViewBuilder
  func connectorSearch(
    text: Binding<String>, enabled: Bool, prompt: LocalizedStringKey
  ) -> some View {
    if enabled { searchable(text: text, prompt: Text(prompt)) } else { self }
  }
}
