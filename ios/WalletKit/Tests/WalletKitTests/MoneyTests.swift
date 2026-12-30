import Foundation
import Testing

@testable import WalletKit

private let us = Locale(identifier: "en_US")
private let germany = Locale(identifier: "de_DE")
private let egypt = Locale(identifier: "ar_EG")
private let india = Locale(identifier: "en_IN")

/// Spaces and direction marks in formatted amounts are invisible, and differ between iOS versions.
private func visible(_ text: String) -> String {
  String(
    text.unicodeScalars.filter {
      !$0.properties.isWhitespace && $0.properties.generalCategory != .format
    })
}

struct MoneyFormatTests {
  @Test(arguments: [
    (123_450, "USD", us, "$1,234.50"),
    (123_450, "USD", germany, "1.234,50$"),
    (5, "USD", us, "$0.05"),
    (0, "USD", us, "$0.00"),
    (-250, "USD", us, "-$2.50"),
    (1_234, "JPY", us, "¥1,234"),
    // One more than a Double can count to. It would show …992.
    (9_007_199_254_740_993, "USD", us, "$90,071,992,547,409.93"),
    (Int64.max, "USD", us, "$92,233,720,368,547,758.07"),
    (Int64.min, "USD", us, "-$92,233,720,368,547,758.08"),
  ])
  func formats(minorUnits: Int64, currency: String, locale: Locale, expected: String) {
    let money = Money(minorUnits: minorUnits, currency: currency)
    #expect(visible(money.formatted(locale: locale)) == expected)
  }

  @Test func arabicUsesItsOwnDigits() {
    let text = Money(minorUnits: 123_450, currency: "USD").formatted(locale: egypt)
    #expect(text.contains("١٬٢٣٤٫٥٠"))
  }

  @Test func activityShowsASign() {
    #expect(Money(minorUnits: 250, currency: "USD").formattedWithSign(locale: us) == "+$2.50")
    #expect(Money(minorUnits: -250, currency: "USD").formattedWithSign(locale: us) == "-$2.50")
  }
}

struct AmountInputTests {
  @Test(arguments: [
    ("12", us, 1_200),
    ("12.5", us, 1_250),
    ("12.50", us, 1_250),
    (" 0.01 ", us, 1),
    (".5", us, 50),
    ("5.", us, 500),
    ("1,234.50", us, 123_450),
    ("12,50", germany, 1_250),
    ("1.234,50", germany, 123_450),
    ("١٢٫٥٠", egypt, 1_250),
    ("1,00,000", india, 10_000_000),
    ("92233720368547758.07", us, Int64.max),
  ])
  func reads(text: String, locale: Locale, minorUnits: Int64) throws {
    let money = try AmountInput.parse(text, currency: "USD", locale: locale)
    #expect(money == Money(minorUnits: minorUnits, currency: "USD"))
  }

  @Test(arguments: [
    ("", us, AmountInput.Problem.empty),
    ("  ", us, .empty),
    ("0", us, .zero),
    ("0.00", us, .zero),
    ("-5", us, .notAnAmount),
    ("$5", us, .notAnAmount),
    ("1e3", us, .notAnAmount),
    ("½", us, .notAnAmount),
    ("1.2.3", us, .notAnAmount),
    (".", us, .notAnAmount),
    ("1.005", us, .tooManyDecimals),
    // Meant as one and a half by someone with a German habit. Must not become 150 dollars.
    ("1,50", us, .notAnAmount),
    ("1,2345", us, .notAnAmount),
    ("1.50", germany, .notAnAmount),
    ("92233720368547758.08", us, .tooLarge),
    ("999999999999999999999", us, .tooLarge),
    ("9,999,999,999,999,999,999,999", us, .tooLarge),
  ])
  func refuses(text: String, locale: Locale, problem: AmountInput.Problem) {
    #expect(throws: problem) {
      try AmountInput.parse(text, currency: "USD", locale: locale)
    }
  }

  @Test func yenHaveNoDecimals() throws {
    #expect(try AmountInput.parse("500", currency: "JPY", locale: us).minorUnits == 500)
    #expect(throws: AmountInput.Problem.tooManyDecimals) {
      try AmountInput.parse("5.0", currency: "JPY", locale: us)
    }
  }

  @Test(arguments: [us, germany, egypt, india])
  func whatTheAppWritesItCanRead(locale: Locale) throws {
    var random = SystemRandomNumberGenerator()
    for _ in 0..<200 {
      let cents = Int64.random(in: 1...100_000_000_000, using: &random)
      let text = (Decimal(cents) / 100).formatted(.number.locale(locale))
      #expect(
        try AmountInput.parse(text, currency: "USD", locale: locale).minorUnits == cents, "\(text)")
    }
  }
}
