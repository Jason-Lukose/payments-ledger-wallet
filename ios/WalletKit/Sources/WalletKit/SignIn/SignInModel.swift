import Foundation
import Observation

/// Who is signed in, for the screens. Starts, restores and ends sessions.
@MainActor @Observable
public final class SignInModel {

  public enum State {
    /// Looking for a saved sign-in.
    case starting
    case signedOut
    case signingIn
    case signedIn(SignedIn)
    /// Nothing new can start any more. This only takes a moment, also without a network.
    case signingOut
  }

  /// Everything that belongs to one sign-in. Its `api` stops working when the sign-in ends.
  public struct SignedIn: Sendable {
    public let api: WalletAPI
    let session: Session
  }

  /// What to tell the person. The screen chooses the words.
  public enum Message: Equatable, Sendable {
    case noConnection
    case signInFailed
    case signInExpired
    case serverProblem
  }

  public private(set) var state = State.starting
  /// Nil until the API has said who signed in. After that it is also known without a network.
  public private(set) var profile: Profile?
  /// There is one whenever there is a profile.
  public private(set) var wallet: Wallet?
  public private(set) var message: Message?

  private let server: SignInServer
  private let apiURL: URL
  private let transport: any Transport
  private let browser: any SignInBrowser
  private let store: any TokenStore
  private let walletStore: WalletStore
  private let limit: ApprovalLimit
  private let connectivity: any Connectivity
  private let defaults: UserDefaults
  private let now: @Sendable () -> Date
  /// Tests replace it, so that they don't have to wait.
  var retryTiming = RetryTiming.real

  public init(
    server: SignInServer, apiURL: URL, transport: any Transport, browser: any SignInBrowser,
    store: any TokenStore, walletStore: WalletStore, limit: ApprovalLimit,
    connectivity: any Connectivity, defaults: UserDefaults = .standard,
    now: @escaping @Sendable () -> Date = { .now }
  ) {
    self.server = server
    self.apiURL = apiURL
    self.transport = transport
    self.browser = browser
    self.store = store
    self.walletStore = walletStore
    self.limit = limit
    self.connectivity = connectivity
    self.defaults = defaults
    self.now = now
  }

  /// Whether the tokens in the Keychain may be used. They outlive the app, but this setting doesn't.
  /// So after a reinstall it is false, and the old tokens are deleted. The same happens if they
  /// could not be deleted at sign-out.
  private var mayRestore: Bool {
    get { defaults.bool(forKey: "signedIn") }
    set { defaults.set(newValue, forKey: "signedIn") }
  }

  /// Call once, when the app starts.
  public func start() async {
    guard case .starting = state else { return }
    guard mayRestore else {
      try? store.delete()
      await walletStore.deleteAllCaches()
      state = .signedOut
      return
    }
    guard let tokens = try? store.load() else {
      state = .signedOut
      return
    }
    await begin(tokens)
  }

  public func signIn() async {
    guard case .signedOut = state else { return }
    state = .signingIn
    message = nil
    do {
      let tokens = try await BrowserSignIn(server: server, browser: browser).run()
      try await save(tokens)
      await begin(tokens)
    } catch {
      state = .signedOut
      switch error as? SignInError {
      case .cancelled: break
      case .noAnswer: message = .noConnection
      default: message = .signInFailed
      }
    }
  }

  /// Works offline too. The phone forgets the tokens first, then Keycloak is told.
  public func signOut() async {
    guard case .signedIn(let signedIn) = state else { return }
    await end(signedIn, message: nil)
  }

  /// For any screen that gets `APIError.signInNeeded`. Does nothing if that sign-in is already over,
  /// so a late error of the last person can't sign out the next one.
  public func signInExpired(_ expired: SignedIn) async {
    guard isCurrent(expired) else { return }
    await end(expired, message: .signInExpired)
  }

  /// Asks the API who is signed in. Also for a "Try again" button.
  public func loadProfile() async {
    guard case .signedIn(let signedIn) = state else { return }
    message = nil
    do {
      let profile = try await signedIn.api.me()
      await signedIn.session.remember(profile)
      await show(profile, for: signedIn)
    } catch APIError.signInNeeded {
      await signInExpired(signedIn)
    } catch {
      guard isCurrent(signedIn), !(error is CancellationError) else { return }
      message = error as? APIError == .noAnswer ? .noConnection : .serverProblem
    }
  }

  /// Call this when the app comes to the foreground.
  public func cameToForeground() async {
    if let wallet {
      await wallet.resume()
    } else {
      await loadProfile()
    }
  }

  // MARK: - One sign-in

  private func save(_ tokens: Tokens) async throws {
    do {
      try store.save(tokens)
      // Only now. Otherwise, if the app is killed in between, it could restore what is still there
      // from the last person.
      mayRestore = true
    } catch {
      // Don't leave a sign-in at Keycloak that nobody can use or end.
      await server.endSession(refreshToken: tokens.refreshToken)
      throw error
    }
  }

  private func begin(_ tokens: Tokens) async {
    let session = Session(tokens: tokens, store: store, server: server, now: now) {
      [weak self] session in
      await self?.expired(session)
    }
    let api = WalletAPI(baseURL: apiURL, transport: transport, tokens: session)
    let signedIn = SignedIn(api: api, session: session)
    state = .signedIn(signedIn)
    if let profile = tokens.profile {
      await show(profile, for: signedIn)
    }
    await loadProfile()
  }

  private func show(_ profile: Profile, for signedIn: SignedIn) async {
    guard isCurrent(signedIn) else { return }
    self.profile = profile
    guard wallet == nil else { return }
    let wallet = Wallet(
      profile: profile, api: signedIn.api, store: walletStore, limit: limit,
      connectivity: connectivity, timing: retryTiming)
    self.wallet = wallet
    await wallet.resume()
  }

  private func expired(_ session: Session) async {
    guard case .signedIn(let signedIn) = state, signedIn.session === session else { return }
    await end(signedIn, message: .signInExpired)
  }

  /// The sign-in must be the current one. Nobody can sign in until the wallet is closed.
  private func end(_ signedIn: SignedIn, message: Message?) async {
    state = .signingOut
    mayRestore = false
    let refreshToken = await signedIn.session.end()
    await wallet?.close()
    wallet = nil
    profile = nil
    self.message = message
    state = .signedOut
    if let refreshToken {
      await server.endSession(refreshToken: refreshToken)
    }
  }

  private func isCurrent(_ signedIn: SignedIn) -> Bool {
    guard case .signedIn(let current) = state else { return false }
    return current.session === signedIn.session
  }
}
