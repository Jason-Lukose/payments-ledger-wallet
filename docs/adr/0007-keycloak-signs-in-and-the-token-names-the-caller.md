# 7. Keycloak signs people in, and the token names the caller

Date: 2026-12-30. Status: accepted.

## Context
Every request must come from a known person, who may only touch their own money. The app will run on a
phone, where a built-in secret can be extracted.

## Options
- **Our own passwords and sessions:** no extra service, but password storage, lockout and recovery
  become our responsibility.
- **Keycloak with opaque tokens:** sign-out takes effect at once, but every request asks Keycloak.
- **Keycloak with signed tokens (JWT)**, which the API checks itself.

## Decision
Authorization code flow with PKCE, which needs no secret in the app. Access tokens last 5 minutes.
Refresh tokens work once. Every endpoint needs a token unless a rule says otherwise.

The caller's id comes only from the token, never from the request, and every service method takes it.
Something that belongs to someone else answers `404`, exactly like something that doesn't exist,
because a `403` would confirm that it exists. `OwnershipIT` gets its list of endpoints from the
application, so a new endpoint without an ownership check fails the build.

## Downside accepted
- After sign-out, an access token still works until it expires, for up to 5 minutes.
- Transfers and lookups name a person by username, so a signed-in user can learn whether a username
  exists. That is needed to pay someone. Rate limits slow it down.
- Five wrong passwords lock a user out for a minute, so anyone who knows a username can cause that.
