package com.ledgerwallet.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.domain.EntryType;
import com.ledgerwallet.ledger.support.TestIssuer;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.TestPropertySource;

/** An account's history. Transfers cost 3 cents here, so that fees appear in it. */
@TestPropertySource(properties = "ledger.transfer-fee=3")
class ActivityIT extends WalletTestBase {

  private static final int FEE = 3;

  @Test
  void everyKindOfEntryFromBothSides() {
    User alice = newUser("Alice", 1_000);
    User bob = newUser("Bob");
    String transfer = id(post(alice, "/v1/transfers", newKey(), payment(bob, 100)), "transferId");
    ok(post(bob, "/v1/transfers/" + transfer + "/refunds", newKey(), amount(40)));
    String hold = id(post(alice, "/v1/holds", newKey(), payment(bob, 200)), "holdId");
    ok(post(bob, "/v1/holds/" + hold + "/capture", newKey(), amount(150)));
    reverse(latestEntry(alice)); // the capture
    String undone = id(post(alice, "/v1/transfers", newKey(), payment(bob, 50)), "transferId");
    reverse(latestEntry(bob)); // the transfer, but not its fee
    reverse(latestEntry(alice, "FEE"));
    reverse(latestEntry(alice, "DEPOSIT"), 422); // some of it is gone
    ok(post(alice, "/v1/deposits", newKey(), amount(5)));
    reverse(latestEntry(alice));
    ok(post(alice, "/v1/holds", newKey(), payment(bob, 1))); // moves nothing, so it isn't listed

    assertThat(summary(alice))
        .containsExactly(
            item("REVERSAL", -5, null, null, null),
            item("DEPOSIT", 5, null, null, null),
            item("REVERSAL", FEE, null, undone, null),
            item("REVERSAL", 50, bob, undone, null),
            item("FEE", -FEE, null, undone, null),
            item("TRANSFER", -50, bob, undone, null),
            item("REVERSAL", 150, bob, null, hold),
            item("CAPTURE", -150, bob, null, hold),
            item("REFUND", 40, bob, transfer, null),
            item("FEE", -FEE, null, transfer, null),
            item("TRANSFER", -100, bob, transfer, null),
            item("DEPOSIT", 1_000, null, null, null));
    assertThat(summary(bob))
        .containsExactly(
            item("REVERSAL", -50, alice, undone, null),
            item("TRANSFER", 50, alice, undone, null),
            item("REVERSAL", -150, alice, null, hold),
            item("CAPTURE", 150, alice, null, hold),
            item("REFUND", -40, alice, transfer, null),
            item("TRANSFER", 100, alice, transfer, null));
    assertBalance(alice, 1_000 - 100 - FEE + 40, 1);
    assertBalance(bob, 60, 0);
    assertThat(sum(history(alice, 100))).isEqualTo(1_000 - 100 - FEE + 40);
    assertThat(sum(history(bob, 100))).isEqualTo(60);
  }

  @Test
  void theSenderIsToldTheFeeAndAReplayRepeatsIt() {
    User alice = newUser("Alice", 1_000);
    User bob = newUser("Bob");
    String key = newKey();
    HttpResponse<String> first = post(alice, "/v1/transfers", key, payment(bob, 100));

    assertThat(ok(first)).containsEntry("feeMinor", FEE).containsEntry("amountMinor", 100);
    assertThat(post(alice, "/v1/transfers", key, payment(bob, 100)).body()).isEqualTo(first.body());
    String path = "/v1/transfers/" + id(first, "transferId");
    assertThat(ok(get(alice, path))).containsEntry("feeMinor", FEE);
    assertThat(ok(get(bob, path))).doesNotContainKey("feeMinor");
  }

  @Test
  void everyPageSizeGivesTheSameHistory() {
    User alice = newUser("Alice");
    for (int cents = 1; cents <= 21; cents++) {
      ok(post(alice, "/v1/deposits", newKey(), amount(cents)));
    }
    List<Map<String, Object>> all = history(alice, 100);
    assertThat(all).extracting(item -> item.get("amountMinor")).startsWith(21, 20).endsWith(2, 1);

    // 1, 7 and 21 divide the length exactly: the last page is full, and still must be the last.
    for (int limit : List.of(1, 2, 7, 20, 21, 22)) {
      assertThat(history(alice, limit)).as("limit %d", limit).isEqualTo(all);
    }
    Map<String, Object> byDefault = page(alice, "");
    assertThat(items(byDefault)).isEqualTo(all.subList(0, 20));
    assertThat(byDefault).containsKey("nextCursor");
    assertThat(page(alice, "?limit=21")).containsOnlyKeys("items");
  }

  /** Every combination of types, in every page size, against the whole history. */
  @Test
  void everyPageSizeGivesTheSameFilteredHistory() {
    User alice = newUser("Alice", 1_000);
    User bob = newUser("Bob", 1_000);
    for (int cents = 1; cents <= 3; cents++) {
      String transfer =
          id(post(alice, "/v1/transfers", newKey(), payment(bob, cents)), "transferId");
      ok(post(bob, "/v1/transfers/" + transfer + "/refunds", newKey(), amount(1)));
      String hold = id(post(alice, "/v1/holds", newKey(), payment(bob, cents)), "holdId");
      ok(post(bob, "/v1/holds/" + hold + "/capture", newKey(), amount(cents)));
      reverse(latestEntry(alice));
      ok(post(alice, "/v1/deposits", newKey(), amount(cents)));
    }

    List<Map<String, Object>> all = history(alice, 100);
    assertThat(all)
        .extracting(item -> item.get("type"))
        .contains((Object[]) names(EntryType.values()));
    for (Set<String> types : combinations()) {
      List<Map<String, Object>> expected =
          all.stream().filter(item -> types.contains(item.get("type").toString())).toList();
      for (int limit : List.of(1, 2, 3, 7, 100)) {
        assertThat(history(alice, limit, filter(types)))
            .as("%s, limit %d", types, limit)
            .isEqualTo(expected);
      }
    }
    assertThat(history(bob, 2, "&type=FEE")).as("only the sender pays a fee").isEmpty();
  }

  private static String[] names(EntryType... types) {
    return Stream.of(types).map(EntryType::name).toArray(String[]::new);
  }

  private static String filter(Set<String> types) {
    return types.stream().map(type -> "&type=" + type).collect(Collectors.joining());
  }

  /** All 63 sets of one or more types. */
  private static List<Set<String>> combinations() {
    String[] names = names(EntryType.values());
    return IntStream.range(1, 1 << names.length)
        .mapToObj(bits ->
            IntStream.range(0, names.length)
                .filter(i -> (bits >> i & 1) == 1)
                .mapToObj(i -> names[i])
                .collect(Collectors.toSet()))
        .toList();
  }

  @Test
  void aCursorOfAnotherTypeStillMarksItsPosition() {
    User alice = newUser("Alice", 5);
    ok(post(alice, "/v1/transfers", newKey(), payment(newUser("Bob"), 1)));
    ok(post(alice, "/v1/deposits", newKey(), amount(6)));
    String transfer = latestEntry(alice, "TRANSFER");

    assertThat(items(page(alice, "?type=DEPOSIT&cursor=" + transfer)))
        .extracting(item -> item.get("amountMinor"))
        .containsExactly(5);
  }

  @Test
  void anEmptyHistory() {
    assertThat(page(newUser("Alice"), "")).isEqualTo(Map.of("items", List.of()));
  }

  /**
   * Reads all pages again and again while four threads move money in and out. Entries that are
   * newer than the first page may be missing, but nothing between its first and the account's
   * oldest. The same goes for a list of only the fees and deposits.
   */
  @Test
  void noGapsOrRepeatsWhileMoneyIsMoving() throws Exception {
    User alice = newUser("Alice", 100_000);
    User bob = newUser("Bob", 100_000);
    AtomicBoolean stop = new AtomicBoolean();
    List<List<String>> readings = new ArrayList<>();
    List<List<String>> filteredReadings = new ArrayList<>();
    String filter = "&type=FEE&type=DEPOSIT";
    try (ExecutorService threads = Executors.newFixedThreadPool(4)) {
      List<Future<?>> movers = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        User from = i % 2 == 0 ? alice : bob;
        User to = i % 2 == 0 ? bob : alice;
        movers.add(
            threads.submit(() -> {
              while (!stop.get()) {
                ok(post(from, "/v1/transfers", newKey(), payment(to, 1)));
              }
            }));
      }
      try {
        for (int i = 0; i < 25; i++) {
          readings.add(entryIds(history(alice, 7)));
          filteredReadings.add(entryIds(history(alice, 7, filter)));
        }
      } finally {
        stop.set(true);
      }
      for (Future<?> mover : movers) {
        mover.get();
      }
    }

    List<Map<String, Object>> complete = history(alice, 100);
    assertNoGapsOrRepeats(readings, entryIds(complete));
    assertNoGapsOrRepeats(
        filteredReadings,
        entryIds(
            complete.stream()
                .filter(item -> Set.of("FEE", "DEPOSIT").contains(item.get("type").toString()))
                .toList()));
    for (User user : List.of(alice, bob)) {
      assertBalance(user, sum(history(user, 100)), 0);
    }
  }

  private static void assertNoGapsOrRepeats(List<List<String>> readings, List<String> complete) {
    assertThat(complete).doesNotHaveDuplicates();
    assertThat(readings.getLast().size())
        .as("money moved")
        .isGreaterThan(readings.getFirst().size());
    for (List<String> reading : readings) {
      int newest = complete.indexOf(reading.getFirst());
      assertThat(reading).isEqualTo(complete.subList(newest, complete.size()));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "limit=0",
        "limit=-1",
        "limit=101",
        "cursor=",
        "cursor=nonsense",
        "cursor=1-1-1-1-1",
        "cursor=00000000-0000-0000-0000-000000000000",
        "type=",
        "type=&type=FEE"
      })
  void aBadLimitOrCursorOrAnEmptyTypeIsRefused(String query) {
    User alice = newUser("Alice", 5);

    refused(activity(alice, alice, "?" + query), 400, "VALIDATION_FAILED");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"limit=ten", "type=HOLD", "type=transfer", "type=TRANSFER&type=HOLD", "type=0"})
  void aLimitOrTypeThatDoesNotExistIsRefused(String query) {
    User alice = newUser("Alice", 5);

    refused(activity(alice, alice, "?" + query), 400, "MALFORMED_REQUEST");
  }

  @Test
  void someoneElsesAccountOrCursorRevealsNothing() {
    User alice = newUser("Alice", 5);
    ok(post(alice, "/v1/deposits", newKey(), amount(6)));
    User mallory = newUser("Mallory", 1);
    String cursor = (String) page(alice, "?limit=1").get("nextCursor");
    HttpResponse<String> noAccount =
        get(mallory, "/v1/accounts/" + UUID.randomUUID() + "/activity");
    HttpResponse<String> noCursor = activity(mallory, mallory, "?cursor=" + UUID.randomUUID());
    refused(noAccount, 404, "NOT_FOUND");
    refused(noCursor, 400, "VALIDATION_FAILED");

    assertThat(activity(mallory, alice, "").body()).isEqualTo(noAccount.body());
    assertThat(activity(mallory, alice, "?type=DEPOSIT").body()).isEqualTo(noAccount.body());
    assertThat(activity(mallory, alice, "?cursor=" + cursor).body()).isEqualTo(noAccount.body());
    assertThat(activity(mallory, mallory, "?cursor=" + cursor).body()).isEqualTo(noCursor.body());
  }

  /**
   * An account that has been quiet while others were busy: the case where PostgreSQL is tempted to
   * walk back through everyone's postings until it has found enough of this account's. A filter by
   * a type that hardly exists tempts it to start from the entries instead.
   */
  @Test
  void aPageReadsOnlyItsOwnPostings() throws SQLException {
    User alice = newUser("Alice");
    addDeposits(alice, 5_000);
    addDeposits(newUser("Bob"), 15_000);

    assertReadsOnlyItsOwnPostings(ActivityReads.PAGE, alice, List.of());
    for (List<String> types : List.of(List.of("DEPOSIT"), List.of("CAPTURE", "REFUND"))) {
      assertReadsOnlyItsOwnPostings(ActivityReads.FILTERED_PAGE, alice, types);
    }
  }

  private void assertReadsOnlyItsOwnPostings(String query, User user, List<String> types) {
    String plan =
        String.join(
            "\n",
            jdbc.sql("EXPLAIN " + query)
                .param("account", user.account())
                .param("before", Long.MAX_VALUE)
                .param("types", types)
                .param("limit", 21)
                .query(String.class)
                .list());

    assertThat(plan)
        .as("types %s", types)
        .contains("Index Scan Backward using postings_account_id_id_idx on postings")
        .doesNotContain("postings_pkey", "Seq Scan on postings", "Seq Scan on journal_entries");
  }

  /** Written directly, because making this many through the API would take minutes. */
  private static void addDeposits(User user, int entries) throws SQLException {
    try (Connection owner = ownerConnection();
        Statement sql = owner.createStatement()) {
      owner.setAutoCommit(false);
      sql.execute(
          """
          CREATE TEMP TABLE made ON COMMIT DROP AS
          SELECT uuidv7() AS entry FROM generate_series(1, %1$d);
          INSERT INTO journal_entries (id, type, currency) SELECT entry, 'DEPOSIT', 'USD' FROM made;
          INSERT INTO postings (entry_id, account_id, direction, amount_minor, currency)
          SELECT entry, a.id, CASE a.kind WHEN 'SYSTEM' THEN 'DEBIT' ELSE 'CREDIT' END, 1, 'USD'
            FROM made, accounts a WHERE a.id = '%2$s' OR a.code = 'TEST_FUNDING';
          UPDATE account_balances b
             SET balance_minor = balance_minor
                 + CASE a.kind WHEN 'SYSTEM' THEN -%1$d ELSE %1$d END
            FROM accounts a
           WHERE a.id = b.account_id AND (a.id = '%2$s' OR a.code = 'TEST_FUNDING');
          """
              .formatted(entries, user.account()));
      owner.commit();
      owner.setAutoCommit(true);
      sql.execute("ANALYZE postings, journal_entries, accounts");
    }
  }

  private void reverse(String entry) {
    reverse(entry, 200);
  }

  private void reverse(String entry, int status) {
    HttpResponse<String> response =
        send(
            postRequest(TestIssuer.operatorToken(), "/v1/entries/" + entry + "/reversal", null)
                .header(KEY, newKey()));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
  }

  private String latestEntry(User user, String type) {
    return history(user, 100).stream()
        .filter(item -> item.get("type").equals(type))
        .findFirst()
        .orElseThrow()
        .get("entryId")
        .toString();
  }

  private HttpResponse<String> activity(User reader, User owner, String query) {
    return get(reader, "/v1/accounts/" + owner.account() + "/activity" + query);
  }

  private Map<String, Object> page(User user, String query) {
    return ok(activity(user, user, query));
  }

  private List<Map<String, Object>> history(User user, int limit) {
    return history(user, limit, "");
  }

  /** Follows the cursors to the end. */
  private List<Map<String, Object>> history(User user, int limit, String filter) {
    List<Map<String, Object>> all = new ArrayList<>();
    String next = "?limit=" + limit + filter;
    while (next != null) {
      Map<String, Object> page = page(user, next);
      Object cursor = page.get("nextCursor");
      // A page that promises another is full, and only a history with nothing in it is empty.
      if (cursor != null) {
        assertThat(items(page)).hasSize(limit);
      } else if (!all.isEmpty()) {
        assertThat(items(page)).isNotEmpty();
      }
      all.addAll(items(page));
      next = cursor == null ? null : "?limit=" + limit + filter + "&cursor=" + cursor;
    }
    return all;
  }

  private static List<Map<String, Object>> items(Map<String, Object> page) {
    return JsonPath.read(page, "$.items");
  }

  private static List<String> entryIds(List<Map<String, Object>> items) {
    return items.stream().map(item -> item.get("entryId").toString()).toList();
  }

  private static long sum(List<Map<String, Object>> items) {
    return items.stream().mapToLong(item -> number(item, "amountMinor")).sum();
  }

  private static String id(HttpResponse<String> response, String field) {
    return (String) ok(response).get(field);
  }

  /** The history without its times and entry ids, which differ every time. */
  private List<Map<String, Object>> summary(User user) {
    return history(user, 100).stream()
        .map(item -> {
          Map<String, Object> rest = new HashMap<>(item);
          assertThat(rest.remove("entryId")).isNotNull();
          assertThat(rest.remove("createdAt")).isNotNull();
          assertThat(rest.remove("currency")).isEqualTo("USD");
          return rest;
        })
        .toList();
  }

  private static Map<String, Object> item(
      String type, int amountMinor, User counterparty, String transferId, String holdId) {
    Map<String, Object> item = new HashMap<>();
    item.put("type", type);
    item.put("amountMinor", amountMinor);
    if (counterparty != null) {
      item.put("counterparty", counterparty.person());
    }
    if (transferId != null) {
      item.put("transferId", transferId);
    }
    if (holdId != null) {
      item.put("holdId", holdId);
    }
    return item;
  }
}
