package com.ledgerwallet.ledger.web;

import com.ledgerwallet.ledger.service.MoneyResult;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The errors that are particular to one endpoint, for the OpenAPI document. Those that any endpoint
 * can give, such as a missing token, are added by {@link OpenApiConfiguration}.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Refusals {

  ErrorCode[] value() default {};

  /** Refused by the ledger, and stored under the idempotency key. */
  MoneyResult.Code[] stored() default {};
}
