package com.ledgerwallet.ledger.service;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Adds a second transfer service that charges a fee, for tests that want both in one database.
 * Import this class and ask for {@code @Qualifier("transfersWithFee")}; without the qualifier a
 * test still gets the ordinary one. It is in this package because the constructor is not public.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TransfersWithFee {

  public static final long FEE = 3;

  @Bean(defaultCandidate = false)
  TransferService transfersWithFee(
      JdbcClient jdbc, Ledger ledger, IdempotentExecutor executor, PaymentProperties payments) {
    return new TransferService(
        jdbc, ledger, executor, new PaymentProperties(payments.holdDuration(), FEE));
  }
}
