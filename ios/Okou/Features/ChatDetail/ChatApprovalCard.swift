import ChatData
import SwiftUI

struct ChatApprovalCard: View {
  let api: ChatActionClient
  let url: URL
  let loadsState: Bool
  let approvals: ApprovalCardRegistry
  @Environment(\.scenePhase) private var scenePhase
  @State private var icon: ChatConnectorConfirmationIcon?
  @ScaledMetric(relativeTo: .body) private var side = OkouIconSize.inline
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
    case "completed":
      return view.isConnectorAuthorization
        ? String(localized: "Connected") : String(localized: "Completed")
    default: return String(localized: "Cancelled")
    }
  }

  @ViewBuilder private var connectorMark: some View {
    if case .catalog(let catalog) = icon {
      ConnectorLogo(icon: catalog, fallback: "link", pointSize: OkouIconSize.inline)
    } else if case .customPNG(let bytes) = icon, let image = UIImage(data: bytes) {
      Image(uiImage: image).renderingMode(.original).resizable().scaledToFit()
        .frame(width: side, height: side)
    } else {
      OkouIcon("link", size: OkouIconSize.inline)
    }
  }

  var body: some View {
    Group {
      if let mail = view?.mailReview {
        switch mail {
        case .draft(let id):
          MailDraftCard(store: approvals.mailDraft(id), loadsState: loadsState)
        case .batch(let id):
          MailDraftBatchEntry(
            action: ChatMailDraftBatchAction(batchID: id, url: url),
            approvals: approvals, loadsState: loadsState)
        }
      } else if let view, view.isConnectorAuthorization {
        if view.status == "pending" {
          Link(destination: url) {
            ChatCardSummary(
              title: String(localized: "Connect account"), icon: connectorMark,
              subtitle: nil, status: String(localized: "Connect"))
          }
          .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
        } else {
          ChatCardSummary(
            title: String(localized: "Connect account"), icon: connectorMark,
            subtitle: nil, status: status, showsDisclosure: false)
        }
      } else {
        reviewButton
      }
    }
    .task(id: loadsState) { if loadsState { await refresh() } }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active, loadsState, !busy,
        view?.status == "pending"
      {
        Task { await refresh(onReturn: true) }
      }
    }
  }

  private var reviewButton: some View {
    Button {
      presented = true
    } label: {
      ChatCardSummary(
        title: view?.dialog.title ?? String(localized: "Approval request"),
        icon: "checkmark.shield", subtitle: nil, status: status)
    }
    .buttonStyle(.plain)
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

  private func refresh(onReturn: Bool = false) async {
    do {
      let current = try await api.read()
      try Task.checkCancellation()
      if onReturn && (busy || view?.status != "pending") { return }
      errorMessage = nil
      view = current
      selected = nil
      icon = nil
      if current.isConnectorAuthorization, current.status == "pending" {
        let mark = try? await api.confirmationIcon(for: current)
        if !Task.isCancelled, view?.status == "pending" { icon = mark }
      }
    } catch {
      guard !Task.isCancelled else { return }
      if onReturn && (busy || view?.status != "pending") { return }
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
