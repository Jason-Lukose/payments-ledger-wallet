package com.ledgerwallet.ledger.ratelimit;

import com.ledgerwallet.ledger.security.Caller;
import com.ledgerwallet.ledger.web.ErrorCode;
import com.ledgerwallet.ledger.web.ProblemWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.function.Predicate;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;

/** Refuses a request with 429 when its user has sent too many. */
class RateLimitInterceptor implements HandlerInterceptor {

  private final RateLimiter limiter;
  private final Predicate<HttpServletRequest> isLimited;
  private final ProblemWriter problems;

  RateLimitInterceptor(
      RateLimiter limiter, Predicate<HttpServletRequest> isLimited, ProblemWriter problems) {
    this.limiter = limiter;
    this.isLimited = isLimited;
    this.problems = problems;
  }

  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
      throws IOException {
    if (!isLimited.test(request)) {
      return true;
    }
    // Spring Security has already refused everyone without a valid token, so there is a caller.
    Caller caller = (Caller) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
    long seconds = limiter.secondsToWait(caller.id());
    if (seconds == 0) {
      return true;
    }
    response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(seconds));
    problems.write(response, ErrorCode.TOO_MANY_REQUESTS);
    return false;
  }
}
