package com.ledgerwallet.ledger.profile;

import com.ledgerwallet.ledger.profile.SignInResult.Ready;
import com.ledgerwallet.ledger.profile.SignInResult.Refused;
import com.ledgerwallet.ledger.security.Caller;
import com.ledgerwallet.ledger.web.ErrorCode;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ProfileController {

  private final ProfileService profiles;

  ProfileController(ProfileService profiles) {
    this.profiles = profiles;
  }

  @GetMapping("/v1/me")
  ResponseEntity<?> me(@AuthenticationPrincipal Caller caller) {
    return switch (profiles.signIn(caller)) {
      case Ready(Profile profile) -> ResponseEntity.ok(profile);
      case Refused.USERNAME_TAKEN -> ErrorCode.USERNAME_TAKEN.problem().response();
      case Refused.PROFILE_NOT_ALLOWED -> ErrorCode.PROFILE_NOT_ALLOWED.problem().response();
    };
  }

  @GetMapping("/v1/recipients/{username}")
  ResponseEntity<?> recipient(@PathVariable String username) {
    return profiles
        .findRecipient(username)
        .<ResponseEntity<?>>map(ResponseEntity::ok)
        .orElseGet(() -> ErrorCode.NOT_FOUND.problem().response());
  }
}
