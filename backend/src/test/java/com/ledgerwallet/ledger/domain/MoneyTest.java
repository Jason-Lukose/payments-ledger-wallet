package com.ledgerwallet.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class MoneyTest {

  @Test
  void addsSubtractsAndNegatesPastZero() {
    assertThat(usd(5).plus(usd(7))).isEqualTo(usd(12));
    assertThat(usd(5).minus(usd(7))).isEqualTo(usd(-2));
    assertThat(usd(-2).negated()).isEqualTo(usd(2));
  }

  @Test
  void zeroIsNeitherPositiveNorNegative() {
    assertThat(usd(0).isPositive()).isFalse();
    assertThat(usd(0).isNegative()).isFalse();
    assertThat(usd(1).isPositive()).isTrue();
    assertThat(usd(-1).isNegative()).isTrue();
  }

  @Test
  void overflowThrowsInBothDirections() {
    assertThatThrownBy(() -> usd(Long.MAX_VALUE).plus(usd(1)))
        .isInstanceOf(ArithmeticException.class);
    assertThatThrownBy(() -> usd(Long.MIN_VALUE).plus(usd(-1)))
        .isInstanceOf(ArithmeticException.class);
    assertThatThrownBy(() -> usd(Long.MAX_VALUE).minus(usd(-1)))
        .isInstanceOf(ArithmeticException.class);
    assertThatThrownBy(() -> usd(Long.MIN_VALUE).minus(usd(1)))
        .isInstanceOf(ArithmeticException.class);
    assertThatThrownBy(() -> usd(Long.MIN_VALUE).negated()).isInstanceOf(ArithmeticException.class);
  }

  @Test
  void refusesToMixCurrencies() {
    Money euros = new Money(1, "EUR");

    assertThatThrownBy(() -> usd(1).plus(euros)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> usd(1).minus(euros)).isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"usd", "US", "USDD", "U5D", " USD"})
  void refusesMalformedCurrency(String currency) {
    assertThatThrownBy(() -> new Money(1, currency)).isInstanceOf(IllegalArgumentException.class);
  }

  private static Money usd(long minorUnits) {
    return new Money(minorUnits, "USD");
  }
}
