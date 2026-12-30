package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class IdempotencyIT extends ServiceTestBase {

  private final UUID alice = UUID.randomUUID();
  private final UUID bob = UUID.randomUUID();
  private final String key = newKey();
  private UUID from;
  private UUID to;

  @BeforeEach
  void openAccounts() {
    from = openFunded(alice, 500);
    to = openAccount(bob);
  }

  @Test
  void aReplayedTransferReturnsTheSameResultAndMovesNothing() {
    TransferCommand command = new TransferCommand(alice, key, from, to, usd(100));

    MoneyResult first = transferService.transfer(command);
    MoneyResult second = transferService.transfer(command);

    assertThat(first).isInstanceOf(Completed.class);
    assertThat(second).isEqualTo(first);
    assertThat(balanceOf(from)).isEqualTo(400);
    assertThat(transfersFrom(from)).isEqualTo(1);
  }

  @Test
  void aReplayedDepositReturnsTheSameResult() {
    DepositCommand command = new DepositCommand(bob, key, to, usd(100));

    MoneyResult first = transferService.deposit(command);

    assertThat(transferService.deposit(command)).isEqualTo(first);
    assertThat(balanceOf(to)).isEqualTo(100);
  }

  @Test
  void theSameKeyWithAnyChangedFieldIsRefusedAndTheRecordIsKept() {
    TransferCommand original = new TransferCommand(alice, key, from, to, usd(100));
    MoneyResult first = transferService.transfer(original);
    UUID otherAccount = openAccount(bob);
    String stored = storedRecord(alice);

    for (TransferCommand changed :
        new TransferCommand[] {
          new TransferCommand(alice, key, from, to, usd(101)),
          new TransferCommand(alice, key, from, otherAccount, usd(100)),
          new TransferCommand(alice, key, otherAccount, to, usd(100)),
          new TransferCommand(alice, key, from, to, new Money(100, "EUR"))
        }) {
      assertThat(transferService.transfer(changed))
          .isEqualTo(new Rejected(Code.IDEMPOTENCY_KEY_REUSED));
    }

    assertThat(balanceOf(from)).isEqualTo(400);
    assertThat(balanceOf(otherAccount)).isZero();
    assertThat(storedRecord(alice)).isEqualTo(stored);
    assertThat(transferService.transfer(original)).isEqualTo(first);
  }

  /** Milestone 1 stored results without the keys for fees and holds. */
  @Test
  void aResultStoredByMilestone1IsStillReplayed() {
    TransferCommand command = new TransferCommand(alice, key, from, to, usd(100));
    UUID entry = UUID.randomUUID();
    UUID transfer = UUID.randomUUID();
    storeAsMilestone1Did(
        command,
        """
        {"code": null, "entryId": "%s", "transferId": "%s", "fromAccountId": "%s",
         "toAccountId": "%s", "amountMinor": 100, "currency": "USD"}
        """
            .formatted(entry, transfer, from, to));

    assertThat(transferService.transfer(command))
        .isEqualTo(new Completed(entry, transfer, from, to, usd(100)));
    assertThat(balanceOf(from)).isEqualTo(500);
  }

  @Test
  void aRefusalStoredByMilestone1IsStillReplayed() {
    TransferCommand command = new TransferCommand(alice, key, from, to, usd(100));
    storeAsMilestone1Did(
        command,
        """
        {"code": "INSUFFICIENT_FUNDS", "entryId": null, "transferId": null, "fromAccountId": null,
         "toAccountId": null, "amountMinor": null, "currency": null}
        """);

    assertThat(transferService.transfer(command)).isEqualTo(new Rejected(Code.INSUFFICIENT_FUNDS));
    assertThat(balanceOf(from)).isEqualTo(500);
  }

  private void storeAsMilestone1Did(TransferCommand command, String result) {
    byte[] hash =
        IdempotentExecutor.hash(
            "TRANSFER",
            List.of(
                command.callerId().toString(),
                command.fromAccountId().toString(),
                command.toAccountId().toString(),
                Long.toString(command.amount().minorUnits()),
                command.amount().currency()));
    // One statement cannot insert the row and set its result, and a row without one cannot commit.
    new TransactionTemplate(new JdbcTransactionManager(dataSource))
        .executeWithoutResult(status -> {
          jdbc.sql(
                  "INSERT INTO idempotency_keys (caller_id, idempotency_key, operation,"
                      + " request_hash) VALUES (:caller, :key, 'TRANSFER', :hash)")
              .param("caller", command.callerId())
              .param("key", command.idempotencyKey())
              .param("hash", hash)
              .update();
          jdbc.sql(
                  "UPDATE idempotency_keys SET result = CAST(:result AS jsonb)"
                      + " WHERE caller_id = :caller AND idempotency_key = :key")
              .param("result", result)
              .param("caller", command.callerId())
              .param("key", command.idempotencyKey())
              .update();
        });
  }

  @Test
  void aKeyUsedForADepositCannotBeUsedForATransfer() {
    transferService.deposit(new DepositCommand(alice, key, from, usd(100)));

    assertThat(transferService.transfer(new TransferCommand(alice, key, from, to, usd(100))))
        .isEqualTo(new Rejected(Code.IDEMPOTENCY_KEY_REUSED));
    assertThat(balanceOf(from)).isEqualTo(600);
    assertThat(balanceOf(to)).isZero();
  }

  @Test
  void aRejectionIsReplayedEvenAfterTheMoneyArrives() {
    TransferCommand command = new TransferCommand(alice, key, from, to, usd(900));
    assertThat(transferService.transfer(command)).isEqualTo(new Rejected(Code.INSUFFICIENT_FUNDS));

    transferService.deposit(new DepositCommand(alice, newKey(), from, usd(1000)));

    assertThat(transferService.transfer(command)).isEqualTo(new Rejected(Code.INSUFFICIENT_FUNDS));
    assertThat(balanceOf(from)).isEqualTo(1500);
    assertThat(transfersFrom(from)).isZero();
  }

  @Test
  void twoCallersCanUseTheSameKey() {
    transferService.transfer(new TransferCommand(alice, key, from, to, usd(100)));

    MoneyResult bobs = transferService.transfer(new TransferCommand(bob, key, to, from, usd(30)));

    assertThat(bobs).isInstanceOf(Completed.class);
    assertThat(balanceOf(from)).isEqualTo(430);
    assertThat(balanceOf(to)).isEqualTo(70);
  }

  @Test
  void anAttemptThatRolledBackLeavesTheKeyUsable() {
    TransferCommand command = new TransferCommand(alice, key, from, to, usd(100));
    TransferService failing =
        serviceOver(sql -> {
          if (sql.startsWith("INSERT INTO transfers")) {
            throw new SQLException("injected failure", "XX000");
          }
        });
    assertThatThrownBy(() -> failing.transfer(command)).hasStackTraceContaining("injected failure");

    assertThat(transferService.transfer(command)).isInstanceOf(Completed.class);
    assertThat(balanceOf(from)).isEqualTo(400);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "   ", "nul\u0000", "caf\u00e9"})
  void aMalformedKeyThrowsAndStoresNothing(String badKey) {
    assertThatThrownBy(
            () -> transferService.transfer(new TransferCommand(alice, badKey, from, to, usd(1))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(keysStoredFor(alice)).isEqualTo(1); // only the opening deposit
  }

  @Test
  void theLongestAllowedKeyWorksAndOneCharacterMoreThrows() {
    assertThat(
            transferService.transfer(new TransferCommand(alice, "k".repeat(255), from, to, usd(1))))
        .isInstanceOf(Completed.class);
    assertThatThrownBy(() ->
            transferService.transfer(new TransferCommand(alice, "k".repeat(256), from, to, usd(1))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aSimultaneousDuplicateWaitsForTheFirstThenReplaysIt() throws Exception {
    TransferCommand command = new TransferCommand(alice, key, from, to, usd(100));
    CountDownLatch firstIsAboutToCommit = new CountDownLatch(1);
    CountDownLatch letFirstCommit = new CountDownLatch(1);
    TransferService pausing =
        serviceOver(sql -> {
          if (sql.equals("COMMIT")) {
            firstIsAboutToCommit.countDown();
            if (!letFirstCommit.await(20, TimeUnit.SECONDS)) {
              throw new SQLException("the test never released the commit");
            }
          }
        });

    try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
      Future<MoneyResult> first = threads.submit(() -> pausing.transfer(command));
      assertThat(firstIsAboutToCommit.await(10, TimeUnit.SECONDS)).isTrue();
      Future<MoneyResult> duplicate = threads.submit(() -> transferService.transfer(command));

      awaitBlocked("INSERT INTO idempotency_keys");
      assertThat(duplicate.isDone()).isFalse();
      letFirstCommit.countDown();

      MoneyResult result = first.get(10, TimeUnit.SECONDS);
      assertThat(result).isInstanceOf(Completed.class);
      assertThat(duplicate.get(10, TimeUnit.SECONDS)).isEqualTo(result);
    }
    assertThat(balanceOf(from)).isEqualTo(400);
    assertThat(transfersFrom(from)).isEqualTo(1);
  }

  private String storedRecord(UUID caller) {
    return jdbc.sql(
            "SELECT encode(request_hash, 'hex') || result::text FROM idempotency_keys"
                + " WHERE caller_id = :caller AND idempotency_key = :key")
        .param("caller", caller)
        .param("key", key)
        .query(String.class)
        .single();
  }

  private long keysStoredFor(UUID caller) {
    return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE caller_id = :caller")
        .param("caller", caller)
        .query(Long.class)
        .single();
  }
}
