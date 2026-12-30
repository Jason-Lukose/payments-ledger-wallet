package com.ledgerwallet.ledger.profile;

import com.ledgerwallet.ledger.profile.SignInResult.Ready;
import com.ledgerwallet.ledger.profile.SignInResult.Refused;
import com.ledgerwallet.ledger.security.Caller;
import com.ledgerwallet.ledger.web.ErrorCode;
import com.ledgerwallet.ledger.web.Refusals;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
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

  @Operation(
      summary = "Read your profile",
      description = "The first request creates it, together with an empty wallet.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = Profile.class)))
  @Refusals({ErrorCode.USERNAME_TAKEN, ErrorCode.PROFILE_NOT_ALLOWED})
  @GetMapping("/v1/me")
  ResponseEntity<?> me(@AuthenticationPrincipal Caller caller) {
    return switch (profiles.signIn(caller)) {
      case Ready(Profile profile) -> ResponseEntity.ok(profile);
      case Refused.USERNAME_TAKEN -> ErrorCode.USERNAME_TAKEN.problem().response();
      case Refused.PROFILE_NOT_ALLOWED -> ErrorCode.PROFILE_NOT_ALLOWED.problem().response();
    };
  }

  @Operation(summary = "Check who a username belongs to, before paying them")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = Recipient.class)))
  @Refusals({ErrorCode.NOT_FOUND, ErrorCode.TOO_MANY_REQUESTS})
  @GetMapping("/v1/recipients/{username}")
  ResponseEntity<?> recipient(@PathVariable String username) {
    return profiles
        .findRecipient(username)
        .<ResponseEntity<?>>map(ResponseEntity::ok)
        .orElseGet(() -> ErrorCode.NOT_FOUND.problem().response());
  }
}
