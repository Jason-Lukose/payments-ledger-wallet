package com.ledgerwallet.ledger.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * The header that lets a client repeat a request safely. Controllers check its {@link #FORMAT};
 * this class refuses a request that has it twice. Spring would join the two values with a comma,
 * and the client could not tell which key its payment was stored under.
 */
@Component
public class IdempotencyKey implements HandlerInterceptor, WebMvcConfigurer {

  public static final String HEADER = "Idempotency-Key";

  /**
   * 1 to 255 printable ASCII characters. The first is not a space, so a key is never blank; HTTP
   * drops spaces around a header value anyway.
   */
  public static final String FORMAT = "^[!-~][ -~]{0,254}$";

  private final ProblemWriter problems;

  IdempotencyKey(ProblemWriter problems) {
    this.problems = problems;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(this);
  }

  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
      throws IOException {
    if (Collections.list(request.getHeaders(HEADER)).size() <= 1) {
      return true;
    }
    problems.write(response, ErrorCode.VALIDATION_FAILED);
    return false;
  }
}
