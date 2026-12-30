package com.ledgerwallet.ledger.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** One page of a user's holds. {@code nextCursor} is left out on the last page. */
@JsonInclude(JsonInclude.Include.NON_NULL)
record HoldPage(List<HoldDetails> items, @Nullable String nextCursor) {}
