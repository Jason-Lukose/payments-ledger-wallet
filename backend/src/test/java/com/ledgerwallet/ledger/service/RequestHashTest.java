package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class RequestHashTest {

  @Test
  void isStableAndThirtyTwoBytes() {
    byte[] hash = IdempotentExecutor.hash("TRANSFER", List.of("a", "b"));

    assertThat(hash).hasSize(32).isEqualTo(IdempotentExecutor.hash("TRANSFER", List.of("a", "b")));
  }

  @Test
  void movingCharactersBetweenFieldsChangesTheHash() {
    assertThat(IdempotentExecutor.hash("T", List.of("ab", "c")))
        .isNotEqualTo(IdempotentExecutor.hash("T", List.of("a", "bc")))
        .isNotEqualTo(IdempotentExecutor.hash("Ta", List.of("b", "c")))
        .isNotEqualTo(IdempotentExecutor.hash("T", List.of("abc")));
  }
}
