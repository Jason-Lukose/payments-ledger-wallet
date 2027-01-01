import SwiftUI
import WalletKit

/// Everything that moved money, newest first. `ActivityList` decides what to load and show.
struct ActivityView: View {
  let wallet: Wallet
  let profile: Profile

  private var list: ActivityList { wallet.activity }

  var body: some View {
    List {
      if !list.items.isEmpty {
        if list.isSaved || list.problem != nil {
          OldActivityNote(list: list)
        }
        Section {
          ForEach(list.items) { item in
            NavigationLink(value: item) { ActivityRow(item: item) }
          }
          OlderActivity(list: list)
        }
      }
    }
    .overlay {
      if list.items.isEmpty { NoActivity(list: list) }
    }
    .refreshable { await list.reload() }
    .navigationTitle("Activity")
    .navigationSubtitle(list.filter == .all ? Text(verbatim: "") : Text(list.filter.name))
    .navigationDestination(for: ActivityItem.self) { item in
      ActivityDetailView(detail: list.detail(of: item))
    }
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) { filterMenu }
    }
    // At first, and whenever the account was read again, as after a payment.
    .task(id: wallet.account.snapshot?.readAt) { await list.update() }
    // VoiceOver doesn't notice new text by itself.
    .onChange(of: list.problem) { _, problem in
      if let problem {
        AccessibilityNotification.Announcement(String(localized: problem.explanation)).post()
      }
    }
  }

  private var filterMenu: some View {
    Menu {
      Picker("Show", selection: Binding(get: { list.filter }, set: { list.choose($0) })) {
        ForEach(ActivityFilter.allCases, id: \.self) { Text($0.name) }
      }
    } label: {
      Label(
        "Filter",
        systemImage: list.filter == .all
          ? "line.3.horizontal.decrease" : "line.3.horizontal.decrease.circle.fill")
    }
    .accessibilityValue(Text(list.filter.name))
  }
}

/// Says that what follows may be old, and how old.
private struct OldActivityNote: View {
  let list: ActivityList

  var body: some View {
    Section {
      VStack(alignment: .leading, spacing: 4) {
        if let problem = list.problem {
          Text(problem.explanation)
        } else {
          Text("Updating…")
        }
        if let readAt = list.readAt {
          Text("Last updated \(readAt.forActivity)").foregroundStyle(.secondary)
        }
      }
      .font(.subheadline)
      if list.problem != nil {
        Button("Try again") { Task { await list.reload() } }
      }
    }
  }
}

/// The end of the list: loads the next page when it comes into view.
private struct OlderActivity: View {
  let list: ActivityList

  private struct Position: Hashable {
    let count: Int
    let isIdle: Bool
  }

  var body: some View {
    if list.isSaved {
      Text("Only your newest activity is saved on this phone.")
        .font(.subheadline)
        .foregroundStyle(.secondary)
    } else if let problem = list.olderProblem {
      Text(problem.explanation).font(.subheadline)
      Button("Try again") { Task { await list.loadOlder() } }
    } else if list.isPaused {
      Button("Look further back") { Task { await list.loadOlder() } }
    } else if list.hasOlder {
      ProgressView()
        .frame(maxWidth: .infinity)
        .accessibilityLabel("Loading more")
        // Again after each page, in case it was too short to push this row off the screen.
        .task(id: Position(count: list.items.count, isIdle: list.loading == nil)) {
          await list.loadOlder()
        }
    }
  }
}

/// Instead of the list, when there is nothing in it.
private struct NoActivity: View {
  let list: ActivityList

  var body: some View {
    if let problem = list.problem {
      message("Can't show your activity", "exclamationmark.triangle", problem.explanation) {
        Button("Try again") { Task { await list.reload() } }
      }
    } else if let problem = list.olderProblem {
      message("Can't show your activity", "exclamationmark.triangle", problem.explanation) {
        Button("Try again") { Task { await list.loadOlder() } }
      }
    } else if list.isPaused {
      message("Nothing found yet", "magnifyingglass", "There may be more further back.") {
        Button("Look further back") { Task { await list.loadOlder() } }
      }
    } else if list.loading != nil || list.readAt == nil {
      ProgressView("Loading your activity")
    } else if list.filter == .all {
      message("No activity yet", "list.bullet", "Money you send or receive shows up here.")
    } else {
      message(
        "Nothing found", "line.3.horizontal.decrease", "You have no activity of this type.")
    }
  }

  private func message(
    _ title: LocalizedStringResource, _ symbol: String, _ text: LocalizedStringResource,
    @ViewBuilder action: () -> some View = { EmptyView() }
  ) -> some View {
    ContentUnavailableView {
      Label {
        Text(title)
      } icon: {
        Image(systemName: symbol)
      }
    } description: {
      Text(text)
    } actions: {
      action()
    }
  }
}
