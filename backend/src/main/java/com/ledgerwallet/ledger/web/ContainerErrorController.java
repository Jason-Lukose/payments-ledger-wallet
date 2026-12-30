package com.ledgerwallet.ledger.web;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tomcat sends a request here when it failed outside a controller, where {@link
 * ApiExceptionHandler} cannot see it. Replaces Spring Boot's default error page.
 */
@RestController
class ContainerErrorController implements ErrorController {

  private static final Logger LOG = LoggerFactory.getLogger(ContainerErrorController.class);

  @RequestMapping("${spring.web.error.path:/error}")
  ResponseEntity<ApiProblem> error(HttpServletRequest request) {
    Object failure = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
    if (failure instanceof IOException) {
      // The connection to the client failed while its request was being read. Tomcat sends that
      // here even though Spring already answered it. A phone losing its signal is no fault of the
      // server, and anyone can cause this without signing in, so by default it is not logged.
      // Turning this class up to DEBUG shows it, without the message, which may quote the client.
      // An IOException inside a controller goes to ApiExceptionHandler instead.
      LOG.debug("A request could not be read: {}", failure.getClass().getName());
      return ErrorCode.MALFORMED_REQUEST.problem().response();
    }
    if (failure instanceof Throwable unexpected) {
      return ApiExceptionHandler.logged(ErrorCode.INTERNAL_ERROR.problem(), unexpected).response();
    }
    // No status means that someone opened this address directly.
    Object status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
    return ErrorCode.forStatus(status instanceof Integer s ? s : 404).problem().response();
  }
}
