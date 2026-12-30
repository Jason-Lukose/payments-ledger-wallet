package com.ledgerwallet.ledger.api;

import java.util.UUID;

/**
 * @param postedMinor everything in the account
 * @param pendingMinor the part reserved by holds, including overdue ones until the money is given
 *     back
 * @param availableMinor what can be spent: posted minus pending
 */
record AccountBalance(
    UUID accountId, long postedMinor, long pendingMinor, long availableMinor, String currency) {}
