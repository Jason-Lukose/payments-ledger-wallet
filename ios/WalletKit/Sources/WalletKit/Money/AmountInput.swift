import Foundation

/// Reads an amount that a person typed. It refuses anything it isn't sure about, because a wrong
/// guess sends the wrong amount.
public enum AmountInput {

  public enum Problem: Error, Equatable {
    case empty
    case notAnAmount
    /// "1.005" dollars. Rounding would send something other than what was typed.
    case tooManyDecimals
    case tooLarge
    case zero
  }

  public static func parse(
    _ text: String, currency: String, locale: Locale = .current
  ) throws(Problem) -> Money {
    let text = text.trimmingCharacters(in: .whitespaces)
    guard !text.isEmpty else { throw .empty }

    let parts = text.components(separatedBy: locale.decimalSeparator ?? ".")
    guard parts.count <= 2 else { throw .notAnAmount }
    let whole = try wholeNumber(parts[0], locale: locale)
    let fraction = parts.count == 2 ? parts[1] : ""
    guard let fractionDigits = digits(fraction), !(parts[0].isEmpty && fraction.isEmpty) else {
      throw .notAnAmount
    }
    let places = Money.digits(in: currency)
    guard fractionDigits.count <= places else { throw .tooManyDecimals }

    let padding = Array(repeating: 0, count: places - fractionDigits.count)
    var minorUnits: Int64 = 0
    for digit in whole + fractionDigits + padding {
      let (shifted, overflowed) = minorUnits.multipliedReportingOverflow(by: 10)
      let (sum, overflowedToo) = shifted.addingReportingOverflow(Int64(digit))
      guard !overflowed, !overflowedToo else { throw .tooLarge }
      minorUnits = sum
    }
    guard minorUnits > 0 else { throw .zero }
    return Money(minorUnits: minorUnits, currency: currency)
  }

  /// Grouping, as in "1,234", counts only where the locale would put it. In English "1,50" is
  /// probably a European one and a half, and must not become 150.
  private static func wholeNumber(_ text: String, locale: Locale) throws(Problem) -> [Int] {
    let separator = locale.groupingSeparator ?? ","
    guard text.contains(separator) else {
      guard let digits = digits(text) else { throw .notAnAmount }
      return digits
    }
    guard let digits = digits(text.replacingOccurrences(of: separator, with: "")) else {
      throw .notAnAmount
    }
    guard let value = Int64(digits.map(String.init).joined()) else { throw .tooLarge }
    let expected = value.formatted(.number.grouping(.automatic).locale(locale))
    guard
      expected.components(separatedBy: separator).map(\.count)
        == text.components(separatedBy: separator).map(\.count)
    else { throw .notAnAmount }
    return digits
  }

  /// Digits of any script: Arabic keyboards type "١٢٣". Nil if anything else is in there.
  private static func digits(_ text: String) -> [Int]? {
    var digits: [Int] = []
    for character in text {
      guard character.unicodeScalars.count == 1,
        character.unicodeScalars.first?.properties.numericType == .decimal,
        let digit = character.wholeNumberValue
      else { return nil }
      digits.append(digit)
    }
    return digits
  }
}
