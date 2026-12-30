// swift-tools-version: 6.2
import PackageDescription

// Everything except the screens, so that it can be tested without them. macOS is here only so that
// `swift test` can run most of the tests in seconds, without a simulator.
let package = Package(
  name: "WalletKit",
  platforms: [.iOS(.v26), .macOS(.v26)],
  products: [.library(name: "WalletKit", targets: ["WalletKit"])],
  targets: [
    .target(name: "WalletKit"),
    .testTarget(name: "WalletKitTests", dependencies: ["WalletKit"]),
  ]
)
