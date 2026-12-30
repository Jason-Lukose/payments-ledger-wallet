package com.ledgerwallet.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.domain.HoldStatus;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** A user's list of holds. Ownership is in {@link OwnershipIT}. */
class HoldListIT extends WalletTestBase {

  @Test
  void bothSidesFindTheHoldAsTheyWouldReadIt() {
    User alice = newUser("Alice", 1_000);
    User bob = newUser("Bob", 1_000);
    String first = hold(alice, bob, 100);
    String second = hold(bob, alice, 200);
    String third = hold(alice, bob, 300);
    ok(post(bob, "/v1/holds/" + first + "/capture", newKey(), amount(60)));
    ok(post(alice, "/v1/holds/" + second + "/release", newKey(), null));

    for (User user : List.of(alice, bob)) {
      List<Map<String, Object>> expected =
          Stream.of(third, second, first)
              .map(id -> {
                Map<String, Object> hold = new HashMap<>(ok(get(user, "/v1/holds/" + id)));
                assertThat(hold.remove("history")).as("only when read by itself").isNotNull();
                return hold;
              })
              .toList();
      assertThat(page(user, "")).isEqualTo(Map.of("items", expected));
    }
  }

  @Test
  void theFilterUsesTheStatusThatIsShown() throws SQLException {
    User alice = newUser("Alice", 1_000);
    User bob = newUser("Bob");
    String active = hold(alice, bob, 1);
    String captured = hold(alice, bob, 2);
    ok(post(bob, "/v1/holds/" + captured + "/capture", newKey(), amount(2)));
    String released = hold(alice, bob, 3);
    ok(post(bob, "/v1/holds/" + released + "/release", newKey(), null));
    String overdue = overdueHold(alice, bob, 4).toString(); // still ACTIVE in the table

    Map<HoldStatus, String> expected =
        Map.of(
            HoldStatus.ACTIVE, active,
            HoldStatus.CAPTURED, captured,
            HoldStatus.RELEASED, released,
            HoldStatus.EXPIRED, overdue);
    for (User user : List.of(alice, bob)) {
      for (HoldStatus status : HoldStatus.values()) {
        List<Map<String, Object>> found = items(page(user, "?status=" + status));
        assertThat(ids(found)).as("%s", status).containsExactly(expected.get(status));
        assertThat(found.getFirst()).containsEntry("status", status.name());
      }
    }
  }

  @Test
  void everyPageSizeGivesTheSameList() {
    User alice = newUser("Alice", 1_000);
    User bob = newUser("Bob", 1_000);
    List<String> newestFirst = new ArrayList<>();
    List<String> activeOnly = new ArrayList<>();
    for (int i = 0; i < 21; i++) {
      // Three in a row for each side, so that pages end inside and between the two.
      String id = i / 3 % 2 == 0 ? hold(alice, bob, 1) : hold(bob, alice, 1);
      newestFirst.addFirst(id);
      if (i == 0 || i == 7 || i == 10) {
        User payee = i == 10 ? alice : bob;
        ok(post(payee, "/v1/holds/" + id + "/release", newKey(), null));
      } else {
        activeOnly.addFirst(id);
      }
    }

    // 1, 7 and 21 divide the length exactly: the last page is full, and still must be the last.
    for (int limit : List.of(1, 2, 7, 20, 21, 22)) {
      assertThat(all(alice, limit, "")).as("limit %d", limit).isEqualTo(newestFirst);
      assertThat(all(alice, limit, "&status=ACTIVE")).as("%d", limit).isEqualTo(activeOnly);
    }
    Map<String, Object> byDefault = page(alice, "");
    assertThat(ids(items(byDefault))).isEqualTo(newestFirst.subList(0, 20));
    assertThat(byDefault).containsKey("nextCursor");
  }

  @Test
  void anEmptyList() {
    assertThat(page(newUser("Alice", 5), "")).isEqualTo(Map.of("items", List.of()));
  }

  @Test
  void theCursorStillWorksWhenItsHoldNoLongerMatchesTheFilter() {
    User alice = newUser("Alice", 1_000);
    User bob = newUser("Bob");
    String older = hold(alice, bob, 1);
    String newer = hold(alice, bob, 2);
    Map<String, Object> first = page(bob, "?status=ACTIVE&limit=1");
    assertThat(ids(items(first))).containsExactly(newer);

    ok(post(bob, "/v1/holds/" + newer + "/release", newKey(), null));

    assertThat(ids(items(page(bob, "?status=ACTIVE&cursor=" + first.get("nextCursor")))))
        .containsExactly(older);
  }

  /**
   * Bob is the payee of holds that four different people make at the same time, and reads all pages
   * again and again. Holds newer than a reading's first may be missing from it, but nothing between
   * that and his oldest.
   */
  @Test
  void noGapsOrRepeatsWhileOthersMakeHolds() throws Exception {
    User bob = newUser("Bob");
    AtomicBoolean stop = new AtomicBoolean();
    List<List<String>> readings = new ArrayList<>();
    try (ExecutorService threads = Executors.newFixedThreadPool(4)) {
      List<Future<?>> payers = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        User payer = newUser("Payer", 100_000);
        hold(payer, bob, 1); // so that the first reading is not empty
        payers.add(
            threads.submit(() -> {
              while (!stop.get()) {
                // Released at once, because only ten can be active. The list still has them all.
                String id = hold(payer, bob, 1);
                ok(post(bob, "/v1/holds/" + id + "/release", newKey(), null));
              }
            }));
      }
      try {
        for (int i = 0; i < 25; i++) {
          readings.add(all(bob, 7, ""));
        }
      } finally {
        stop.set(true);
      }
      for (Future<?> payer : payers) {
        payer.get();
      }
    }

    List<String> complete = all(bob, 100, "");
    assertThat(complete).doesNotHaveDuplicates();
    assertThat(readings.getLast().size())
        .as("holds were made")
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
        "limit=101",
        "cursor=",
        "cursor=nonsense",
        "cursor=1-1-1-1-1",
        "cursor=00000000-0000-0000-0000-000000000000"
      })
  void aBadLimitOrCursorIsRefused(String query) {
    refused(get(newUser("Alice"), "/v1/holds?" + query), 400, "VALIDATION_FAILED");
  }

  @ParameterizedTest
  @ValueSource(strings = {"limit=ten", "status=OPEN", "status=active"})
  void aLimitOrStatusThatDoesNotExistIsRefused(String query) {
    refused(get(newUser("Alice"), "/v1/holds?" + query), 400, "MALFORMED_REQUEST");
  }

  @Test
  void someoneElsesHoldIsNoCursor() {
    User alice = newUser("Alice", 5);
    User bob = newUser("Bob");
    User mallory = newUser("Mallory", 5);
    hold(mallory, bob, 1);
    HttpResponse<String> missing = get(mallory, "/v1/holds?cursor=" + UUID.randomUUID());
    refused(missing, 400, "VALIDATION_FAILED");

    assertThat(get(mallory, "/v1/holds?cursor=" + hold(alice, bob, 1)).body())
        .isEqualTo(missing.body());
  }

  /**
   * Someone with a few old holds among many newer ones of other people: the case where PostgreSQL
   * is tempted to walk back through everyone's until it has found enough.
   */
  @Test
  void aPageReadsOnlyItsOwnHolds() throws SQLException {
    UUID quiet = UUID.randomUUID();
    // Never committed, so that no other test shares the table with 20,000 holds.
    try (Connection owner = ownerConnection();
        Statement sql = owner.createStatement()) {
      owner.setAutoCommit(false);
      sql.execute(
          """
          CREATE TEMP TABLE people ON COMMIT DROP AS
          SELECT CASE n WHEN 0 THEN CAST('%s' AS uuid) ELSE gen_random_uuid() END AS id, n
            FROM generate_series(0, 200) n;
          INSERT INTO accounts (id, owner_id, kind, currency)
          SELECT id, gen_random_uuid(), 'CUSTOMER', 'USD' FROM people;
          INSERT INTO holds (payer_account_id, payee_account_id, amount_minor, currency, expires_at)
          SELECT payer.id, payee.id, 1, 'USD', now() + interval '7 days'
            FROM people payer JOIN people payee ON payee.n IN (1, 2, 3)
           WHERE payer.n = 0;
          INSERT INTO holds (payer_account_id, payee_account_id, amount_minor, currency, expires_at)
          SELECT payer.id, payee.id, 1, 'USD', now() + interval '7 days'
            FROM generate_series(1, 20000) i
            JOIN people payer ON payer.n = 1 + i %% 200
            JOIN people payee ON payee.n = 1 + (i + 1 + i / 200) %% 200 AND payee.n <> payer.n;
          ANALYZE holds, accounts;
          """
              .formatted(quiet));
      JdbcClient sameConnection = JdbcClient.create(new SingleConnectionDataSource(owner, true));
      List<String> filters = new ArrayList<>();
      filters.add(null);
      Stream.of(HoldStatus.values()).map(HoldStatus::name).forEach(filters::add);
      for (String status : filters) {
        String plan =
            String.join(
                "\n",
                sameConnection
                    .sql("EXPLAIN " + HoldReads.PAGE)
                    .param("caller", UUID.randomUUID())
                    .param("account", quiet)
                    .param("before", new UUID(-1, -1))
                    .param("status", status)
                    .param("limit", 21)
                    .query(String.class)
                    .list());

        assertThat(plan)
            .as("status %s", status)
            .contains(
                "holds_payer_account_id_id_idx",
                "Index Cond: ((payer_account_id = ANY",
                "holds_payee_account_id_id_idx",
                "Index Cond: ((payee_account_id = ANY")
            .doesNotContain("holds_pkey", "holds_active_expires_at_idx", "Seq Scan on holds");
      }
      owner.rollback();
    }
  }

  private String hold(User payer, User payee, long cents) {
    return (String) ok(post(payer, "/v1/holds", newKey(), payment(payee, cents))).get("holdId");
  }

  private Map<String, Object> page(User user, String query) {
    return ok(get(user, "/v1/holds" + query));
  }

  /** Follows the cursors to the end, and returns the ids. */
  private List<String> all(User user, int limit, String filter) {
    List<String> all = new ArrayList<>();
    String next = "?limit=" + limit + filter;
    while (next != null) {
      Map<String, Object> page = page(user, next);
      assertThat(items(page)).hasSizeBetween(1, limit);
      all.addAll(ids(items(page)));
      Object cursor = page.get("nextCursor");
      next = cursor == null ? null : "?limit=" + limit + filter + "&cursor=" + cursor;
    }
    return all;
  }

  private static List<Map<String, Object>> items(Map<String, Object> page) {
    return JsonPath.read(page, "$.items");
  }

  private static List<String> ids(List<Map<String, Object>> items) {
    return items.stream().map(item -> item.get("holdId").toString()).toList();
  }
}
