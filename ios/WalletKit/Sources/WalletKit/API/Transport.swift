import Foundation

/// Sends one request and returns whatever answers. Tests replace it.
public protocol Transport: Sendable {
  func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse)
}

/// The real network.
public final class NetworkTransport: Transport {

  private let session: URLSession

  public init() {
    // Keeps nothing on disk. The usual cache would store balances outside our control.
    let settings = URLSessionConfiguration.ephemeral
    settings.urlCache = nil
    settings.httpCookieStorage = nil
    settings.httpShouldSetCookies = false
    // The server gives up on its database after 15 seconds and says so. Wait a little longer than
    // that, or its answer is lost for nothing.
    settings.timeoutIntervalForRequest = 20
    settings.timeoutIntervalForResource = 30
    settings.waitsForConnectivity = false
    session = URLSession(configuration: settings, delegate: NoRedirects(), delegateQueue: nil)
  }

  public func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
    let (data, response) = try await session.data(for: request)
    guard let response = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
    return (data, response)
  }
}

/// The API never redirects. Following one could take a payment or a token somewhere else.
private final class NoRedirects: NSObject, URLSessionTaskDelegate {
  func urlSession(
    _ session: URLSession, task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest
  ) async -> URLRequest? {
    nil
  }
}
