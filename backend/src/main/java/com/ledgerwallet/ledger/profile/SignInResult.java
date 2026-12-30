package com.ledgerwallet.ledger.profile;

/** What happened when a signed-in user asked for their profile. */
public sealed interface SignInResult {

  record Ready(Profile profile) implements SignInResult {}

  /** Nothing was created. */
  enum Refused implements SignInResult {
    /** A different user already has this username. */
    USERNAME_TAKEN,
    /** The username or display name breaks the rules in the {@code profiles} table. */
    PROFILE_NOT_ALLOWED
  }
}
