package com.ledgerwallet.ledger.critical;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** How often each operation and outcome happened, to prove that a random run was not vacuous. */
final class Tally {

  private final Map<String, LongAdder> counts = new ConcurrentHashMap<>();

  void add(String what) {
    add(what, 1);
  }

  void add(String what, long times) {
    counts.computeIfAbsent(what, w -> new LongAdder()).add(times);
  }

  long totalOf(String prefix) {
    return counts.entrySet().stream()
        .filter(e -> e.getKey().startsWith(prefix))
        .mapToLong(e -> e.getValue().sum())
        .sum();
  }

  void assertMoreThan(long minimum, String what) {
    assertThat(counts.containsKey(what) ? counts.get(what).sum() : 0)
        .as(what)
        .isGreaterThan(minimum);
  }

  void print() {
    new TreeMap<>(counts).forEach((what, count) -> System.out.println("  " + what + ": " + count));
  }
}
