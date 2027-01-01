import AuthenticationServices
import UIKit
import WalletKit

/// The sign-in sheet of iOS. The app can't see what is typed into it.
final class SystemBrowser: NSObject, SignInBrowser {

  /// iOS doesn't keep the sheet alive by itself.
  private var sheet: ASWebAuthenticationSession?
  private var waiting: CheckedContinuation<URL, any Error>?

  func open(_ page: URL, callbackScheme: String) async throws -> URL {
    try await withCheckedThrowingContinuation { continuation in
      waiting = continuation
      // Apple doesn't say which thread this runs on.
      let sheet = ASWebAuthenticationSession(
        url: page, callback: .customScheme(callbackScheme)
      ) { @Sendable callback, error in
        let result = Self.result(callback, error)
        Task { @MainActor in self.finish(result) }
      }
      // A private session shares no cookies with Safari and keeps none afterwards. Otherwise the
      // next person could be signed in as the last one without a password.
      sheet.prefersEphemeralWebBrowserSession = true
      sheet.presentationContextProvider = self
      self.sheet = sheet
      if !sheet.start() { finish(.failure(.failed)) }
    }
  }

  /// Answers once, even if iOS reports a sheet that didn't start in both ways.
  private func finish(_ result: Result<URL, SignInError>) {
    waiting?.resume(with: result.mapError { $0 })
    waiting = nil
    sheet = nil
  }

  private nonisolated static func result(
    _ callback: URL?, _ error: (any Error)?
  ) -> Result<URL, SignInError> {
    if let callback { return .success(callback) }
    let cancelled = (error as? ASWebAuthenticationSessionError)?.code == .canceledLogin
    return .failure(cancelled ? .cancelled : .failed)
  }
}

extension SystemBrowser: ASWebAuthenticationPresentationContextProviding {
  func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
    let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
    guard
      let scene = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first
    else { preconditionFailure("Sign in was tapped, so there is a window") }
    return scene.keyWindow ?? ASPresentationAnchor(windowScene: scene)
  }
}
