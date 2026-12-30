package com.ledgerwallet.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

/**
 * Java writes every field of a record into its toString, so one careless log line would be enough
 * to log a key or a name. This finds every record in the application by itself, so a new one with
 * such a field fails until its toString leaves the field out.
 */
class RecordPrivacyTest {

  private static final String MARKER = "must-not-be-printed";
  private static final Set<String> PRIVATE = Set.of("idempotencyKey", "username", "displayName");

  @TestFactory
  Stream<DynamicTest> noRecordPrintsAKeyOrAName() {
    return records()
        .filter(RecordPrivacyTest::holdsSomethingPrivate)
        .map(type ->
            DynamicTest.dynamicTest(
                type.getSimpleName(),
                () -> assertThat(example(type).toString()).doesNotContain(MARKER)));
  }

  /** Otherwise the test above could pass by finding nothing. */
  @Test
  void theSearchFindsTheRecordsThatMatter() {
    assertThat(records().filter(RecordPrivacyTest::holdsSomethingPrivate))
        .extracting(Class::getSimpleName)
        .contains(
            "Caller",
            "Profile",
            "Recipient",
            "Person",
            "TransferCommand",
            "PaymentRequest",
            "DepositRequest",
            "TransferReceipt");
    assertThat(new Printed(MARKER).toString()).contains(MARKER);
  }

  private record Printed(String username) {}

  private static Stream<Class<?>> records() {
    var scanner = new ClassPathScanningCandidateComponentProvider(false);
    scanner.addIncludeFilter(new AssignableTypeFilter(Record.class));
    return scanner.findCandidateComponents("com.ledgerwallet").stream()
        .<Class<?>>map(found -> load(found.getBeanClassName()))
        .filter(
            type -> location(type).equals(location(LedgerApplication.class))); // no test records
  }

  private static boolean holdsSomethingPrivate(Class<?> type) {
    return Stream.of(type.getRecordComponents())
        .anyMatch(field ->
            isPrivate(field)
                || (field.getType().isRecord() && holdsSomethingPrivate(field.getType())));
  }

  /** In a request, the currency is also just text that a client sent. */
  private static boolean isPrivate(RecordComponent field) {
    return PRIVATE.contains(field.getName())
        || (field.getName().equals("currency")
            && field.getDeclaringRecord().getSimpleName().endsWith("Request"));
  }

  private static Object example(Class<?> type) throws ReflectiveOperationException {
    RecordComponent[] fields = type.getRecordComponents();
    Object[] values = new Object[fields.length];
    for (int i = 0; i < fields.length; i++) {
      values[i] = isPrivate(fields[i]) ? MARKER : value(fields[i].getType());
    }
    Constructor<?> constructor =
        type.getDeclaredConstructor(
            Stream.of(fields).map(RecordComponent::getType).toArray(Class<?>[]::new));
    constructor.setAccessible(true);
    return constructor.newInstance(values);
  }

  private static Object value(Class<?> type) throws ReflectiveOperationException {
    if (type.isRecord()) {
      return example(type);
    }
    if (type.isEnum()) {
      return type.getEnumConstants()[0];
    }
    return switch (type.getSimpleName()) {
      case "String" -> "USD"; // a currency, or a text without rules
      case "UUID" -> UUID.randomUUID();
      case "Instant" -> Instant.EPOCH;
      case "List" -> List.of();
      case "long", "Long" -> 1L;
      case "boolean" -> true;
      default -> throw new IllegalStateException("no example value for " + type);
    };
  }

  private static Class<?> load(String name) {
    try {
      return Class.forName(name);
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String location(Class<?> type) {
    return type.getProtectionDomain().getCodeSource().getLocation().toString();
  }
}
