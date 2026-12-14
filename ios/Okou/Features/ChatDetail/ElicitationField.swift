import ChatData
import ChatDomain
import SwiftUI

struct ElicitationField: View {
  let store: ElicitationStore
  let state: ElicitationStore.Presentation
  let field: ChatElicitation.Field

  private var value: MessageJSON? { state.values[field.id] }

  var body: some View {
    VStack(alignment: .leading, spacing: OkouSpace.xs) {
      Text(verbatim: field.title)
        .font(.okou(.body).weight(.medium))
        .accessibilityAddTraits(.isHeader)
      if !field.required {
        Text("Optional").font(.okou(.footnote)).foregroundStyle(OkouColor.mutedForeground)
      }
      if let description = field.description {
        Text(verbatim: description)
          .font(.okou(.subheadline)).foregroundStyle(OkouColor.mutedForeground)
      }
      control
      if let issue = state.issues[field.id] {
        Text(issue.message, tableName: "ElicitationFeedback")
          .font(.okou(.footnote))
          .foregroundStyle(OkouColor.destructive)
      }
    }
    .accessibilityElement(children: .contain)
  }

  @ViewBuilder private var control: some View {
    switch field.kind {
    case .single(let options):
      ForEach(options, id: \.value) { option in
        choice(option.label, selected: value?.string == option.value) {
          store.edit(field, value: .string(option.value))
        }
      }
      if !field.required && value != nil {
        Button("Clear selection") { store.edit(field, value: nil) }.buttonStyle(.borderless)
      }
    case .multiple(let options, _, _):
      ForEach(options, id: \.value) { option in
        let item = MessageJSON.string(option.value)
        choice(option.label, selected: selections.contains(item), multiple: true) {
          var next = selections
          if let index = next.firstIndex(of: item) {
            next.remove(at: index)
          } else {
            next.append(item)
          }
          store.edit(field, value: .array(next))
        }
      }
    case .boolean:
      Picker(field.title, selection: boolean) {
        if !field.required { Text("Not set").tag(nil as Bool?) }
        Text("Yes").tag(Optional(true))
        Text("No").tag(Optional(false))
      }
      .labelsHidden()
      .pickerStyle(.menu)
    case .number:
      TextField("Enter a number", text: text)
        .keyboardType(.numbersAndPunctuation)
        .accessibilityLabel(Text(verbatim: field.title))
    case .text(_, _, let format):
      TextField(hint(format), text: text, axis: .vertical)
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
        .keyboardType(format == .email ? .emailAddress : format == .uri ? .URL : .default)
        .accessibilityLabel(Text(verbatim: field.title))
    }
  }

  private var text: Binding<String> {
    Binding(
      get: { value?.string ?? "" },
      set: { store.edit(field, value: .string($0)) })
  }

  private var boolean: Binding<Bool?> {
    Binding(
      get: {
        if case .bool(let flag) = value { return flag }
        return nil
      },
      set: { store.edit(field, value: $0.map(MessageJSON.bool)) })
  }

  private var selections: [MessageJSON] {
    if case .array(let items) = value { return items }
    return []
  }

  private func hint(_ format: ChatElicitation.Format?) -> LocalizedStringKey {
    switch format {
    case .date: "YYYY-MM-DD"
    case .dateTime: "YYYY-MM-DDTHH:MM:SSZ"
    case .email: "Email address"
    case .uri: "URL"
    case nil: "Enter a response"
    }
  }

  private func choice(
    _ label: String, selected: Bool, multiple: Bool = false, change: @escaping () -> Void
  ) -> some View {
    Button(action: change) {
      HStack(alignment: .firstTextBaseline, spacing: OkouSpace.sm) {
        OkouIcon(
          selected ? (multiple ? "check" : "circle-check") : (multiple ? "square" : "circle"),
          size: OkouIconSize.inline
        )
        .foregroundStyle(selected ? OkouColor.foreground : OkouColor.mutedForeground)
        Text(verbatim: label)
          .font(.okou(.body)).foregroundStyle(OkouColor.foreground)
          .multilineTextAlignment(.leading).fixedSize(horizontal: false, vertical: true)
      }
      .frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget, alignment: .leading)
      .contentShape(Rectangle())
    }
    .buttonStyle(.plain)
    .accessibilityAddTraits(selected ? .isSelected : [])
  }
}

extension ChatElicitation.Issue {
  fileprivate var message: LocalizedStringKey {
    switch self {
    case .required: "This field is required."
    case .invalid: "Enter a valid value."
    case .integer: "Enter a whole number."
    case .number: "Enter a valid number."
    case .format(.date): "Enter a valid date in YYYY-MM-DD format."
    case .format(.dateTime): "Enter a date and time including the time zone."
    case .format(.uri): "Enter a valid URL."
    case .format(.email): "Enter a valid email address."
    case .minimum(let value):
      "Enter at least \(value.formatted(.number.precision(.significantDigits(1...16))))."
    case .maximum(let value):
      "Enter at most \(value.formatted(.number.precision(.significantDigits(1...16))))."
    case .tooShort(let limit): "Enter at least \(limit) characters."
    case .tooLong(let limit): "Enter at most \(limit) characters."
    case .tooFew(1): "Select at least one option."
    case .tooFew(let limit): "Select at least \(limit)."
    case .tooMany(let limit): "Select at most \(limit)."
    }
  }
}
