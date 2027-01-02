import SwiftUI
import WalletKit

struct HomeView: View {
  let wallet: Wallet
  let profile: Profile

  @State private var isSending = false
  @State private var isAdding = false
  @State private var isRetrying = false
  @State private var wasAway = false
  @Environment(\.scenePhase) private var phase

  var body: some View {
    List {
      CurrentPaymentView(payments: wallet.payments)
      if let snapshot = wallet.account.snapshot {
        BalanceSection(snapshot: snapshot, problem: wallet.account.problem) { retryButton }
        actions
        RecentActivity(items: snapshot.activity.items)
      } else if let problem = wallet.account.problem {
        ContentUnavailableView {
          Label("Can't show your wallet", systemImage: "exclamationmark.triangle")
        } description: {
          Text(problem.explanation)
        } actions: {
          retryButton
        }
      } else {
        ProgressView("Loading your wallet").frame(maxWidth: .infinity)
      }
      Section {
      } footer: {
        Text("Test money only. It has no real value.")
      }
    }
    .navigationTitle("Home")
    .refreshable { await wallet.account.refresh() }
    .onChange(of: phase) { _, phase in
      // What was read before the app was left may be hours old. But at the start, the app also
      // becomes active, and then `RootView` already asks for it.
      if phase == .background { wasAway = true }
      if phase == .active, wasAway {
        wasAway = false
        Task { await wallet.account.refresh() }
      }
    }
    .sheet(isPresented: $isSending) {
      SendView(wallet: wallet, profile: profile)
    }
    .sheet(isPresented: $isAdding) {
      AddMoneyView(payments: wallet.payments, currency: profile.currency)
    }
  }

  private var actions: some View {
    Section {
      Group {
        Button("Send", systemImage: "arrow.up.circle") { isSending = true }
        Button("Add test money", systemImage: "plus.circle") { isAdding = true }
      }
      .disabled(wallet.obstacle != nil)
      // A list shows a disabled row in full strength, as if it still worked.
      .opacity(wallet.obstacle == nil ? 1 : 0.4)
    } footer: {
      if let obstacle = wallet.obstacle {
        Text(obstacle.explanation)
      }
    }
  }

  private var retryButton: some View {
    Button("Try again") {
      isRetrying = true
      Task {
        await wallet.account.refresh()
        isRetrying = false
      }
    }
    .disabled(isRetrying)
  }
}

/// What the person has, and how old that information is.
private struct BalanceSection<RetryButton: View>: View {
  let snapshot: AccountSnapshot
  let problem: APIError?
  @ViewBuilder let retryButton: RetryButton

  var body: some View {
    Section {
      VStack(alignment: .leading) {
        Text("Available").foregroundStyle(.secondary)
        AmountText(snapshot.balance.available)
          .font(.largeTitle.bold())
          // Smaller rather than cut off: part of an amount would be a wrong amount.
          .lineLimit(1)
          .minimumScaleFactor(0.3)
      }
      if snapshot.balance.pendingMinor > 0 {
        VStack(alignment: .leading) {
          LabeledContent("On hold") { AmountText(snapshot.balance.pending) }
          Text("Set aside for a payment that isn't completed yet. You can't spend it now.")
            .font(.footnote)
            .foregroundStyle(.secondary)
        }
      }
      if let problem {
        VStack(alignment: .leading, spacing: 8) {
          Label("This may be out of date", systemImage: "exclamationmark.triangle")
            .font(.headline)
          Text(problem.explanation)
          retryButton
        }
      }
    } footer: {
      Text("Last updated \(snapshot.readAt, format: .dateTime.day().month().hour().minute())")
    }
  }
}

private struct RecentActivity: View {
  let items: [ActivityItem]

  private static let shown = 5

  var body: some View {
    Section {
      if items.isEmpty {
        Text("Nothing yet. Add test money to start.").foregroundStyle(.secondary)
      }
      ForEach(items.prefix(Self.shown)) { ActivityRow(item: $0) }
    } header: {
      Text("Recent activity")
    } footer: {
      if items.count > Self.shown {
        Text("The Activity tab shows everything.")
      }
    }
  }
}

extension PaymentObstacle {
  fileprivate var explanation: LocalizedStringResource {
    switch self {
    case .unfinishedPayment:
      "Your last payment isn't finished yet. You can make a new one when its result is known."
    case .offline: "You can't send or add money without a connection."
    }
  }
}
