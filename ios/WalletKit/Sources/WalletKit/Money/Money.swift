import Foundation

/// An amount in the smallest unit of its currency, such as cents. Never a `Double`: 0.1 has no
/// exact binary value, so sums of doubles drift.
public struct Money: Hashable, Sendable, Codable {
  public let minorUnits: Int64
  public let currency: String

  public init(minorUnits: Int64, currency: String) {
    self.minorUnits = minorUnits
    self.currency = currency
  }

  /// For showing to a person, such as "$1,234.50" or "1.234,50 $".
  public func formatted(locale: Locale = .current) -> String {
    decimal.formatted(style(locale))
  }

  /// With a plus or minus sign, for activity.
  public func formattedWithSign(locale: Locale = .current) -> String {
    decimal.formatted(style(locale).sign(strategy: .always(showZero: false)))
  }

  private func style(_ locale: Locale) -> Decimal.FormatStyle.Currency {
    .currency(code: currency).locale(locale).precision(.fractionLength(Self.digits(in: currency)))
  }

  private var decimal: Decimal {
    Decimal(
      sign: minorUnits < 0 ? .minus : .plus,
      exponent: -Self.digits(in: currency),
      significand: Decimal(minorUnits.magnitude))
  }

  /// How many digits follow the decimal separator: 2 for dollars, 0 for yen.
  static func digits(in currency: String) -> Int {
    let formatter = NumberFormatter()
    formatter.numberStyle = .currency
    formatter.currencyCode = currency
    return formatter.maximumFractionDigits
  }
}
