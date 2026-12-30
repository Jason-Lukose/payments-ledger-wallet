package com.ledgerwallet.ledger.web;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Writes an error from a security filter, which runs before Spring MVC can do it. */
@Component
public class ProblemWriter {

  private static final Logger LOG = LoggerFactory.getLogger(ProblemWriter.class);

  private final JsonMapper json;

  ProblemWriter(JsonMapper json) {
    this.json = json;
  }

  public void write(HttpServletResponse response, ErrorCode code) throws IOException {
    write(response, code.problem());
  }

  /** Logs one line without a stack trace, for failures that need no sign-in to cause. */
  public void writeAndLog(HttpServletResponse response, ErrorCode code, Throwable reason)
      throws IOException {
    UUID id = UUID.randomUUID();
    LOG.error("Request failed with {}, error id {}: {}", code, id, reason.toString());
    write(response, code.problem().withErrorId(id));
  }

  private void write(HttpServletResponse response, ApiProblem problem) throws IOException {
    response.setStatus(problem.status());
    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    response.getOutputStream().write(json.writeValueAsBytes(problem));
  }
}
