package com.ledgerwallet.ledger.web;

import java.io.IOException;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.core.StandardHost;
import org.apache.catalina.valves.ErrorReportValve;
import org.springframework.boot.tomcat.TomcatContextCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

/**
 * Replaces Tomcat's own HTML error page. Tomcat refuses some requests, such as a path with an
 * encoded slash, before Spring sees them.
 */
public class TomcatErrorValve extends ErrorReportValve {

  private static final JsonMapper JSON = new JsonMapper();

  @Override
  protected void report(Request request, Response response, Throwable failure) {
    int status = response.getStatus();
    // The same conditions as Tomcat's version: an error that nothing has answered yet.
    if (status < 400 || response.getContentWritten() > 0 || !response.setErrorReported()) {
      return;
    }
    ApiProblem problem = ErrorCode.forStatus(status).problem();
    // A malformed request also arrives with an exception. Logging those would let anyone fill the
    // log, with text of their choice.
    if (failure != null && problem.status() >= 500) {
      problem = ApiExceptionHandler.logged(problem, failure);
    }
    try {
      response.setStatus(problem.status());
      response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
      response.getOutputStream().write(JSON.writeValueAsBytes(problem));
      response.finishResponse();
    } catch (IOException clientGone) {
      // There is nobody left to answer.
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class Installation {
    @Bean
    TomcatContextCustomizer jsonErrorsFromTomcat() {
      return context ->
          ((StandardHost) context.getParent())
              .setErrorReportValveClass(TomcatErrorValve.class.getName());
    }
  }
}
