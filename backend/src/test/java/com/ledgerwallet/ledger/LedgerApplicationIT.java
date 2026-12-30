package com.ledgerwallet.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.support.PostgresTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class LedgerApplicationIT extends PostgresTestBase {

  @Autowired JdbcClient jdbc;

  @Test
  void connectsToPostgres18AsTheRestrictedRole() {
    assertThat(jdbc.sql("SELECT current_user").query(String.class).single())
        .isEqualTo("ledger_app");
    assertThat(jdbc.sql("SHOW server_version_num").query(String.class).single()).startsWith("18");
  }
}
