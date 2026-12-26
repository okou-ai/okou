import CCStateSwiftUI
import ChatData
import SwiftUI

struct ComputerDetails: View {
  let resources: RemoteDeviceResources
  let id: UUID
  @LoadableValue private var directory: Loadable<ComputerDirectoryRead>
  @LoadableStatus<ComputerDirectoryRead> private var refresh: LoadableState
  @ResolvedValue private var write: RemoteDeviceResources.WriteState?
  @State private var request: ComputerRequest?
  @State private var renaming = false
  @State private var name = ""
  @State private var deleting = false
  @State private var choosingAccess = false
  @Environment(\.dismiss) private var dismiss

  init(resources: RemoteDeviceResources, id: UUID) {
    self.resources = resources
    self.id = id
    _directory = LoadableValue(task: resources.computers, keepLast: true)
    _refresh = LoadableStatus(task: resources.computers)
    _write = ResolvedValue(resources.writeState)
  }

  var body: some View {
    Group {
      switch directory {
      case .loading: OkouLoadingRow("\(computerText("Loading computers…"))")
      case .hasError: ComputerLoadError(resources: resources)
      case .hasData(let snapshot):
        if let entry = snapshot.entry(id) {
          ComputerPresence(entry, refresh: refresh, request: request) { computer, checking in
            content(computer, checking: checking, entry: entry)
          }
        } else {
          Text("This device is unavailable.")
        }
      }
    }
    .navigationTitle(computerText("Computer details"))
    .navigationBarTitleDisplayMode(.inline)
    .modifier(
      ComputerPresentation(resources: resources, request: $request, onDismiss: resources.refresh))
  }

  private func content(_ computer: ChatComputer, checking: Bool, entry: ComputerRead) -> some View {
    Form {
      Section {
        VStack(spacing: OkouSpace.md) {
          ComputerImage(computer: computer).frame(width: 112)
          Text(verbatim: computer.device.displayName)
            .font(.okou(.title3).weight(.semibold))
            .multilineTextAlignment(.center)
          ComputerStatus(computer: computer, checking: checking)
          ComputerActions(
            computer: computer, checking: checking, request: $request,
            retry: { resources.retry(entry) }, offersViewOnly: true)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, OkouSpace.sm)
      }
      if !checking, computer.reachable, computer.supportsResources,
        let connection = computer.connection
      {
        ComputerOverview(resources: resources, deviceID: computer.id, connectionID: connection.id)
          .id(connection.id)
      }
      if !checking, let hint = help(computer) {
        Section {
          Text(hint).font(.okou(.subheadline))
          if computer.reachable || !computer.supports(.desktop) && !computer.supports(.terminal) {
            Button(computerText("Check connection")) { resources.refresh() }
          }
        }
      }
      if !computer.device.control.isEmpty || computer.device.hasNetworkAccess(at: .now) {
        accessSection(computer)
      }
      Section {
        if let platform = computer.platform {
          LabeledContent(computerText("System"), value: platform)
        }
        if let software = computer.device.software {
          let client = computer.isMac ? "Okou Desktop" : "Okou Node"
          LabeledContent(computerText("Client"), value: "\(client) \(software.version)")
        }
        LabeledContent(computerText("Sharing"), value: sharing(computer))
        if !checking, let date = computer.lastSeen, !computer.reachable {
          LabeledContent(computerText("Last seen"), value: date.formatted())
        }
      } header: {
        Text(computerText("Connection details")).okouSectionHeader()
      }
      if let error = write?.error { Text(error).foregroundStyle(OkouColor.destructive) }
    }
    .okouGroupedBackground()
    .refreshable {
      request = nil
      await resources.reload()
    }
    .sheet(isPresented: $choosingAccess) {
      ComputerAccessSheet(resources: resources, computer: computer)
        .presentationDetents([.medium, .large]).presentationDragIndicator(.visible)
    }
    .toolbar {
      if !computer.shared {
        ToolbarItem(placement: .topBarTrailing) {
          Menu {
            Button("Rename device") {
              request = nil
              name = computer.device.displayName
              renaming = true
            }
            Button("Delete device", role: .destructive) {
              request = nil
              deleting = true
            }
          } label: {
            OkouToolbarIcon("ellipsis")
          }
          .disabled(write?.saving == true)
          .accessibilityLabel(computerText("Manage computer"))
        }
      }
    }
    .alert("Rename device", isPresented: $renaming) {
      TextField("Device name", text: $name)
      Button("Cancel", role: .cancel) {}
      Button("Save") {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        Task { await resources.apply(.rename(id, trimmed)) }
      }
      .disabled(computer.shared || !isValidDeviceName(name))
    }
    .alert(Text("Delete \(computer.device.displayName)?"), isPresented: $deleting) {
      Button("Cancel", role: .cancel) {}
      Button("Delete device", role: .destructive) {
        Task {
          if !computer.shared, await resources.apply(.delete(id)), !Task.isCancelled { dismiss() }
        }
      }
    } message: {
      Text("This permanently deletes the device and all its connections.")
    }
  }

  private func accessSection(_ computer: ChatComputer) -> some View {
    Section {
      Button {
        request = nil
        choosingAccess = true
      } label: {
        HStack {
          OkouIcon("shield-check", size: OkouIconSize.standard)
          let hasControl = !computer.device.control.isEmpty
          Text(hasControl ? computerText("Computer access") : computerText("Network access"))
          Spacer(minLength: 0)
          if hasControl {
            TimelineView(.periodic(from: .now, by: 1)) { time in
              Text(computer.access(at: time.date).title)
                .font(.okou(.subheadline))
                .foregroundStyle(OkouColor.mutedForeground)
            }
          }
          OkouIcon("chevron-right", size: OkouIconSize.inline)
            .foregroundStyle(OkouColor.mutedForeground)
        }
      }
      .disabled(write?.saving == true)
      .accessibilityIdentifier("computer-agent-access")
    } header: {
      Text(computerText("Agent access")).okouSectionHeader()
    } footer: {
      Text(
        computerText(
          "This setting applies to the agent across your chats. You can still use the computer yourself."
        )
      )
      .okouSectionNote()
    }
  }

  private func sharing(_ computer: ChatComputer) -> String {
    if computer.shared { return computerText("Shared with me") }
    switch computer.device.sharing?.scope {
    case "organization": return computerText("Workspace")
    case "members": return computerText("Selected members")
    default: return computerText("Only me")
    }
  }

  private func help(_ computer: ChatComputer) -> String? {
    if computer.isAndroid { return nil }
    if computer.needsUpdate { return computerText("Update Okou on this computer to connect.") }
    if computer.host?.status == "offline" {
      return computerText(
        "Keep the computer awake, connected to the internet and running Okou. Then check again.")
    }
    guard computer.reachable else { return nil }
    if computer.isMac, let permissions = computer.host?.permissions,
      !permissions.screenRecording || !permissions.accessibility
    {
      return computerText(
        "In Privacy & Security on your Mac, allow screen recording and accessibility for Okou.")
    }
    if !computer.canOpenTerminal && !computer.canOpenDesktop {
      return computerText("Desktop and Terminal are unavailable on this computer.")
    }
    return nil
  }
}

struct ComputerAccessSummary: View {
  let computer: ChatComputer
  let open: () -> Void

  var body: some View {
    TimelineView(.periodic(from: .now, by: 1)) { time in
      let access = computer.access(at: time.date)
      if access.active || computer.device.hasNetworkAccess(at: time.date) {
        Button(action: open) {
          HStack(spacing: OkouSpace.six) {
            OkouIcon("shield-check", size: OkouIconSize.inline)
            Text(
              access.active
                ? computerText("Agent access") + " · " + access.title
                : computerText("Network access"))
          }
          .frame(maxWidth: .infinity, alignment: .leading)
          .font(.okou(.footnote))
          .foregroundStyle(OkouColor.mutedForeground)
          .contentShape(Rectangle())
        }
        .okouPlainButtonStyle()
      }
    }
  }
}

extension ChatComputer.Access {
  var active: Bool {
    switch self {
    case .allowed, .partial: true
    case .ask, .denied: false
    }
  }

  var title: String {
    switch self {
    case .ask: return computerText("Ask every time")
    case .denied: return computerText("Blocked")
    case .partial: return computerText("Partial access")
    case .allowed(let date):
      guard let date else { return computerText("Always allowed") }
      let style: Date.FormatStyle.DateStyle =
        Calendar.current.isDateInToday(date) ? .omitted : .abbreviated
      return computerText("Until \(date.formatted(date: style, time: .shortened))")
    }
  }
}

private struct ComputerAccessSheet: View {
  let resources: RemoteDeviceResources
  let computer: ChatComputer
  @ResolvedValue private var write: RemoteDeviceResources.WriteState?
  @State private var review: ChatRemoteDevices.Policy?
  @Environment(\.dismiss) private var dismiss

  init(resources: RemoteDeviceResources, computer: ChatComputer) {
    self.resources = resources
    self.computer = computer
    _write = ResolvedValue(resources.writeState)
  }

  var body: some View {
    NavigationStack {
      ScrollView {
        VStack(alignment: .leading, spacing: OkouSpace.md) {
          Text(verbatim: computer.device.displayName)
            .font(.okou(.headline))
          if let review {
            Text(title(review)).font(.okou(.title3).weight(.semibold))
            Text(scope).foregroundStyle(OkouColor.mutedForeground)
            Button(computerText("Confirm access")) { save(.control(review, computer.id)) }
              .buttonStyle(OkouButtonStyle(isPrimary: true))
              .disabled(!computer.device.availablePolicies.contains(review))
            Button(computerText("Choose a different duration")) { self.review = nil }
              .buttonStyle(OkouButtonStyle(isPrimary: false))
          } else {
            choices
          }
          if let error = write?.error { Text(error).foregroundStyle(OkouColor.destructive) }
        }
        .padding(OkouSpace.xl)
        .disabled(write?.saving == true)
      }
      .navigationTitle(
        review == nil ? computerText("Agent access") : computerText("Allow agent access?")
      )
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button("Cancel") { dismiss() }
        }
      }
    }
  }

  private var choices: some View {
    let hasControl = !computer.device.control.isEmpty
    var deadlines = computer.device.services?.compactMap(\.expiresAt) ?? []
    if let expiry = computer.device.resourcePolicy?.expiresAt { deadlines.append(expiry) }
    return TimelineView(.explicit(deadlines.sorted())) { _ in
      let now = Date.now
      VStack(alignment: .leading, spacing: OkouSpace.md) {
        if hasControl { controlChoices(at: now) }
        if computer.device.hasNetworkAccess(at: now) {
          if hasControl { Divider() }
          Button(computerText("Stop network access")) {
            save(.stopNetwork(computer.id))
          }
          .frame(minHeight: OkouControl.minimumTarget)
        }
      }
    }
  }

  @ViewBuilder
  private func controlChoices(at date: Date) -> some View {
    let active = computer.access(at: date).active
    Button(
      active
        ? computerText("Stop access and ask every time") : computerText("Ask every time")
    ) {
      save(.control(nil, computer.id))
    }
    .frame(minHeight: OkouControl.minimumTarget)
    ForEach(computer.device.availablePolicies, id: \.self) { policy in
      Divider()
      Button {
        if policy == .denied { save(.control(.denied, computer.id)) } else { review = policy }
      } label: {
        HStack {
          Text(title(policy))
          Spacer()
          if policy != .denied { OkouIcon("chevron-right", size: OkouIconSize.inline) }
        }
        .frame(minHeight: OkouControl.minimumTarget)
      }
    }
  }

  private var scope: String {
    computerText(
      "Across your chats, the agent can use this computer’s available controls, including commands, files, desktop and resource usage. Network access won’t change."
    )
  }

  private func title(_ policy: ChatRemoteDevices.Policy) -> String {
    switch policy {
    case .oneHour: computerText("Allow for 1 hour")
    case .twentyFourHours: computerText("Allow for 24 hours")
    case .sevenDays: computerText("Allow for 7 days")
    case .fourteenDays: computerText("Allow for 14 days")
    case .thirtyDays: computerText("Allow for 30 days")
    case .always: computerText("Always allow")
    case .denied: computerText("Block access")
    }
  }

  private func save(_ change: RemoteDeviceResources.Mutation) {
    Task {
      if await resources.apply(change), !Task.isCancelled {
        dismiss()
      }
    }
  }
}

func isValidDeviceName(_ name: String) -> Bool {
  let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
  return !trimmed.isEmpty && trimmed.utf16.count <= 120
}
