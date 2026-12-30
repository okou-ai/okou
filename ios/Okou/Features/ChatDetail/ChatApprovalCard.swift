import ChatData
import SwiftUI

struct ChatApprovalCard: View {
  let api: ChatActionClient
  let url: URL
  let loadsState: Bool
  @State private var view: ChatActionView?
  @State private var selected: String?
  @State private var presented = false
  @State private var busy = false
  @State private var errorMessage: String?

  private var status: String {
    if let errorMessage { return errorMessage }
    guard let view else { return String(localized: "Loading request…") }
    if view.continued { return String(localized: "Chat continued") }
    switch view.status {
    case "pending": return view.dialog.description
    case "approved": return String(localized: "Approved")
    case "denied": return String(localized: "Denied")
    case "expired": return String(localized: "Expired")
    case "completed": return String(localized: "Completed")
    default: return String(localized: "Cancelled")
    }
  }

  var body: some View {
    Button {
      presented = true
    } label: {
      ChatCardSummary(
        title: view?.dialog.title ?? String(localized: "Approval request"),
        icon: "checkmark.shield", subtitle: nil, status: status)
    }
    .buttonStyle(.plain)
    .task(id: loadsState) { if loadsState { await refresh() } }
    .sheet(isPresented: $presented) {
      NavigationStack {
        List {
          if let view {
            Section {
              Text(view.dialog.description)
              ForEach(Array(view.dialog.details.enumerated()), id: \.offset) { _, value in
                Text(value)
              }
            } header: {
              Text(view.dialog.title)
            }
            if view.status == "pending" {
              if let option = view.approval {
                let durations = option.durations ?? []
                let duration = selected ?? durations.first
                if durations.count > 1 {
                  let selection = Binding(get: { duration }, set: { selected = $0 })
                  Picker("Duration", selection: selection) {
                    ForEach(durations, id: \.self) { Text($0).tag(Optional($0)) }
                  }
                }
                Button {
                  decide(view, allow: true, duration: duration)
                } label: {
                  HStack {
                    Text("Allow")
                    if let duration { Text(duration) }
                  }
                }
                if view.dialog.actions.contains(where: { $0.id == "deny" }) {
                  Button("Deny", role: .destructive) { decide(view, allow: false, duration: nil) }
                }
              } else {
                Link("Review", destination: url)
              }
            }
          }
          if view?.status != "pending" || errorMessage != nil { Text(status) }
          if busy { ProgressView() }
        }
        .disabled(busy)
        .navigationTitle("Approval request")
        .navigationBarTitleDisplayMode(.inline)
      }
      .interactiveDismissDisabled(busy)
    }
  }

  private func refresh() async {
    do {
      view = try await api.read()
      selected = nil
    } catch {
      guard !Task.isCancelled else { return }
      view = nil
      errorMessage = String(localized: "Unable to load this request.")
    }
  }

  private func decide(_ request: ChatActionView, allow: Bool, duration: String?) {
    guard !busy else { return }
    busy = true
    errorMessage = nil
    Task {
      defer { busy = false }
      do {
        view = try await api.decide(request, allow: allow, duration: duration)
        presented = false
      } catch {
        await refresh()
        if view?.status == "pending" {
          errorMessage =
            (error as? APIClientError)?.statusCode == 409
            ? String(localized: "Options changed. Review before approving.")
            : String(localized: "Could not submit. Try again.")
        }
      }
    }
  }
}
