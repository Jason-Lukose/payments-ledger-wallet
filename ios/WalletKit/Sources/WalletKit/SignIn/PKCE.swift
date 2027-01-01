import CryptoKit
import Foundation

/// Ties the browser half of a sign-in to this app. The browser only ever sees the hash
/// (`challenge`), so someone who steals the code can't use it without the `verifier`.
struct PKCE {
  let verifier: String

  init(verifier: String = randomText()) {
    self.verifier = verifier
  }

  var challenge: String {
    base64URL(Data(SHA256.hash(data: Data(verifier.utf8))))
  }
}

/// 256 random bits. Swift's own generator is cryptographically secure on Apple's systems.
func randomText() -> String {
  base64URL(Data((0..<32).map { _ in UInt8.random(in: .min ... .max) }))
}

/// Base64 with the characters that are safe in a URL, and no padding.
func base64URL(_ data: Data) -> String {
  data.base64EncodedString()
    .replacing("+", with: "-").replacing("/", with: "_").replacing("=", with: "")
}
