package com.ledgerwallet.ledger.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs {@link HoldService#expireOverdue} every {@code ledger.hold-expiry.interval}, one minute by
 * default. A late or missing run is safe: an overdue hold is refused anyway, and only keeps the
 * payer waiting for the money. {@code ledger.hold-expiry.enabled=false} turns it off.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "ledger.hold-expiry.enabled", matchIfMissing = true)
class HoldExpirySchedule {

  private final HoldService holds;

  HoldExpirySchedule(HoldService holds) {
    this.holds = holds;
  }

  @Scheduled(fixedDelayString = "${ledger.hold-expiry.interval:1m}")
  void expireOverdue() {
    holds.expireOverdue();
  }

  // The scheduler's thread would otherwise keep a finished program, such as the demo, running.
  @Bean
  static ThreadPoolTaskSchedulerCustomizer endWithTheProgram() {
    return scheduler -> scheduler.setDaemon(true);
  }
}
