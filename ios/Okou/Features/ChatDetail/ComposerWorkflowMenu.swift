import CCStateSwiftUI
import ChatData
import SwiftUI

struct ComposerWorkflowMenu: View {
  let suggestions: ComposerWorkflowSuggestions
  let availableHeight: CGFloat
  var body: some View {
    StoreProvider(suggestions.resources.store) {
      ComposerWorkflowContent(suggestions: suggestions, availableHeight: availableHeight)
        .id(ObjectIdentifier(suggestions))
    }
  }
}

private struct ComposerWorkflowContent: View {
  private struct ResultIdentity: Hashable {
    let requestID: UUID?
    let query: String?
  }

  let suggestions: ComposerWorkflowSuggestions
  let availableHeight: CGFloat
  @Environment(\.workflowAsSkills) private var asSkills
  @LoadableValue private var results: Loadable<ComposerWorkflowResources.Matches>

  init(suggestions: ComposerWorkflowSuggestions, availableHeight: CGFloat) {
    self.suggestions = suggestions
    self.availableHeight = availableHeight
    _results = LoadableValue(task: suggestions.resources.matches)
  }

  private var title: LocalizedStringKey {
    if asSkills {
      if suggestions.projectID == nil && suggestions.query == "" {
        return "\(String(localized: "Search skills…", table: "ComposerSkills"))"
      }
      return "\(String(localized: "Skills", table: "ComposerSkills"))"
    }
    if suggestions.projectID != nil {
      return "\(String(localized: "Workflows and skills", table: "ComposerSkills"))"
    }
    return suggestions.query == "" ? "Search workflows…" : "Workflows"
  }

  private var dismissLabel: LocalizedStringKey {
    guard suggestions.projectID == nil else { return "Dismiss" }
    return asSkills
      ? "\(String(localized: "Dismiss skill suggestions", table: "ComposerSkills"))"
      : "Dismiss Workflow suggestions"
  }

  var body: some View {
    OkouSuggestionPanel(
      availableHeight: availableHeight,
      header: OkouSuggestionHeader(
        title: title,
        dismissLabel: dismissLabel,
        dismissIdentifier: "dismiss-workflows",
        dismiss: suggestions.dismiss)
    ) { height in
      content(maximumHeight: min(OkouControl.suggestionListHeight, height))
    }
    .accessibilityIdentifier("workflow-menu")
  }

  @ViewBuilder
  private func content(maximumHeight: CGFloat) -> some View {
    switch results {
    case .loading:
      OkouLoadingRow(
        asSkills
          ? "\(String(localized: "Loading skills…", table: "ComposerSkills"))"
          : "Loading Workflows…"
      ).padding(.horizontal, OkouSpace.lg)
    case .hasError(let error):
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        Text(error.localizedDescription).font(.okou(.caption)).foregroundStyle(
          OkouColor.mutedForeground)
        Button("Retry") { suggestions.reload() }
          .frame(minHeight: OkouControl.minimumTarget)
          .okouHoverEffect()
      }.padding(.horizontal, OkouSpace.lg)
    case .hasData(let result):
      VStack(alignment: .leading, spacing: 0) {
        if let missing = result.unavailable {
          Button {
            suggestions.reload()
          } label: {
            switch missing {
            case .workflows:
              if asSkills {
                Text("Retry Okou skills", tableName: "ComposerSkills")
              } else {
                Text("Retry Workflows")
              }
            case .skills: Text("Retry skills", tableName: "ComposerSkills")
            }
          }
          .frame(minHeight: OkouControl.minimumTarget)
          .okouHoverEffect()
          .padding(.horizontal, OkouSpace.lg)
        }
        if result.values.isEmpty {
          if result.unavailable == nil {
            Text("No results").font(.okou(.subheadline)).foregroundStyle(OkouColor.mutedForeground)
              .padding(OkouSpace.lg)
          }
        } else {
          ComposerSuggestionTable(
            items: result.values.map { item($0) },
            selectedIndex: suggestions.selection(in: result.values),
            maximumHeight: maximumHeight,
            accessibilityIdentifier: "workflow-suggestions",
            activate: { id in
              guard let candidate = result.values.first(where: { "workflow-" + $0.id == id })
              else { return }
              suggestions.insert(candidate)
            },
            didDisplay: { owner in suggestions.registerRows(owner, result: result) },
            didDismantle: suggestions.unregisterRows
          )
          .id(ResultIdentity(requestID: result.requestID, query: result.query))
        }
      }
    }
  }

  private func item(_ candidate: ComposerSlashCandidate) -> ComposerSuggestionItem {
    let title: String
    let kind: String?
    let hint: String
    switch candidate {
    case .workflow(let workflow):
      title = workflow.displayName ?? workflow.name
      if asSkills {
        kind =
          suggestions.projectID == nil
          ? nil : String(localized: "Okou skill", table: "ComposerSkills")
        hint = String(localized: "Insert skill", table: "ComposerSkills")
      } else {
        kind =
          suggestions.projectID == nil
          ? nil : String(localized: "Workflow", table: "ComposerSkills")
        hint = String(localized: "Inserts this Workflow into your message")
      }
    case .skill(let skill, _):
      title = skill.name
      kind =
        skill.scope == .workspace
        ? String(localized: "Project skill", table: "ComposerSkills")
        : String(localized: "Personal skill", table: "ComposerSkills")
      hint = String(localized: "Insert skill", table: "ComposerSkills")
    }
    let detail = [kind, candidate.description].compactMap { $0 }.joined(separator: " · ")
    return ComposerSuggestionItem(
      id: "workflow-" + candidate.id, title: title,
      detail: detail.isEmpty ? nil : detail, command: "/" + candidate.name,
      accessibilityLabel: [title, kind, candidate.description].compactMap { $0 }.joined(
        separator: ", "),
      accessibilityHint: hint)
  }
}
