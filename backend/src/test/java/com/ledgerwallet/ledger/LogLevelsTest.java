package com.ledgerwallet.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * The loggers that print whole requests stay off when someone turns on debugging in general. {@code
 * LogPrivacyIT} shows that nothing leaks with these levels.
 */
class LogLevelsTest {

  static class Nothing {}

  // The first two can also be environment variables named DEBUG and TRACE, which other tools use.
  @ParameterizedTest
  @CsvSource({
    "--debug, org.springframework.boot",
    "--trace, org.hibernate.tool.hbm2ddl",
    "--logging.level.root=trace, com.zaxxer.hikari"
  })
  void generalDebuggingDoesNotReachWhatPrintsRequests(String option, String affected) {
    try (var context =
        new SpringApplicationBuilder(Nothing.class).web(WebApplicationType.NONE).run(option)) {

      assertThat(LoggerFactory.getLogger(affected).isDebugEnabled()).isTrue();
      for (String name :
          new String[] {
            "org.apache.coyote.http11.Http11InputBuffer",
            "org.apache.catalina.connector.CoyoteAdapter",
            "org.apache.tomcat.util.http.Parameters",
            "org.hibernate.validator.internal.engine.ValidatorImpl",
            "org.postgresql.core.v3.QueryExecutorImpl",
            "org.springframework.http.converter.json.JacksonJsonHttpMessageConverter",
            "org.springframework.jdbc.core.StatementCreatorUtils",
            "org.springframework.web.servlet.DispatcherServlet",
            "org.springframework.security.web.FilterChainProxy"
          }) {
        Logger logger = LoggerFactory.getLogger(name);
        assertThat(logger.isDebugEnabled()).as(name).isFalse();
      }
      assertThat(
              LoggerFactory.getLogger("org.apache.coyote.http11.Http11Processor").isInfoEnabled())
          .isFalse();
    }
  }
}
