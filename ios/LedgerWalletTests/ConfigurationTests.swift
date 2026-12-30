import Foundation
import Testing

@Test func theAppKnowsWhereItsServersAre() throws {
  for key in ["APIURL", "SignInURL"] {
    let text = try #require(Bundle.main.object(forInfoDictionaryKey: key) as? String)
    let url = try #require(URL(string: text))
    #expect(url.scheme == "http" && url.host() == "localhost", "\(key): \(text)")
  }
}
