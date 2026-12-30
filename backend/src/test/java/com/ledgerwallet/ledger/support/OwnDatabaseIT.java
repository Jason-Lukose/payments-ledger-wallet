package com.ledgerwallet.ledger.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.reconciliation.ReconciliationReport;
import com.ledgerwallet.ledger.reconciliation.ReconciliationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class OwnDatabaseIT extends OwnDatabaseTestBase {

  @Autowired JdbcClient jdbc;
  @Autowired ReconciliationService reconciliation;

  @Test
  void theApplicationUsesANewMigratedDatabase() {
    String database = jdbc.sql("SELECT current_database()").query(String.class).single();
    assertThat(database).startsWith("test_");
    assertThat(databaseUrl).endsWith("/" + database);

    // Only the two seeded system accounts, whatever other test classes have done.
    ReconciliationReport report = reconciliation.reconcile();
    assertThat(report.accountsChecked()).isEqualTo(2);
    assertThat(report.entriesChecked()).isZero();
  }
}
