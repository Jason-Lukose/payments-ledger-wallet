package com.ledgerwallet.ledger.ratelimit;

import com.ledgerwallet.ledger.web.ProblemWriter;
import io.github.bucket4j.TimeMeter;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Two limits per user: one for moving money, and one for looking up recipients, so that nobody can
 * collect a list of usernames. Each has its own count, so using one up leaves the other alone.
 *
 * <p>They run after Spring Security and before the request body is read:
 *
 * <ul>
 *   <li>A request without a valid token, or without the required role, never gets here. Nobody can
 *       use up someone else's allowance.
 *   <li>A malformed request counts, because reading it is work too.
 *   <li>A replay counts. Only the database can tell that it is one, and that is the work to limit.
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RateLimitProperties.class)
class RateLimitConfiguration {

  /** Not the time of day, which can be changed while the server runs. */
  @Bean
  TimeMeter rateLimitClock() {
    return TimeMeter.SYSTEM_NANOTIME;
  }

  @Bean
  WebMvcConfigurer rateLimits(RateLimitProperties limits, TimeMeter clock, ProblemWriter problems) {
    RateLimiter money = new RateLimiter(limits.moneyBurst(), limits.moneyInterval(), clock);
    RateLimiter lookups = new RateLimiter(limits.lookupBurst(), limits.lookupInterval(), clock);
    return new WebMvcConfigurer() {
      @Override
      public void addInterceptors(InterceptorRegistry registry) {
        // Every POST, so that a new endpoint is limited without anyone having to remember it.
        registry
            .addInterceptor(
                new RateLimitInterceptor(
                    money, request -> HttpMethod.POST.matches(request.getMethod()), problems))
            .addPathPatterns("/v1/**")
            .order(Ordered.HIGHEST_PRECEDENCE);
        registry
            .addInterceptor(new RateLimitInterceptor(lookups, _ -> true, problems))
            .addPathPatterns("/v1/recipients/**")
            .order(Ordered.HIGHEST_PRECEDENCE);
      }
    };
  }
}
