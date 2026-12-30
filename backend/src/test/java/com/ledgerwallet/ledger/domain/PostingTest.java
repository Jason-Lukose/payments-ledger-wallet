package com.ledgerwallet.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PostingTest {

  private static final UUID ACCOUNT = UUID.randomUUID();

  @Test
  void creditsRaiseTheBalanceAndDebitsLowerIt() {
    Money five = new Money(5, "USD");

    assertThat(new Posting(ACCOUNT, Direction.CREDIT, five).signedAmount()).isEqualTo(five);
    assertThat(new Posting(ACCOUNT, Direction.DEBIT, five).signedAmount())
        .isEqualTo(new Money(-5, "USD"));
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1, Long.MIN_VALUE})
  void refusesAmountsThatAreNotPositive(long minorUnits) {
    Money amount = new Money(minorUnits, "USD");

    assertThatThrownBy(() -> new Posting(ACCOUNT, Direction.DEBIT, amount))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
