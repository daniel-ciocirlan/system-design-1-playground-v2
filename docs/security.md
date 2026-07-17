# Security notes — the partner integration surface

A threat-model checklist for the auth introduced at S4: what we protect against,
how, and what we consciously defer. Honest deferrals are listed because an
unexplained absence reads as an oversight; these are decisions.

## Two consumer types, two auth models

| | Customers (humans) | Partners (machines) |
|---|---|---|
| Credential | email + password | static bearer token (`tk_live_…`) |
| At rest | **PBKDF2**, 100k iterations, per-user salt | **SHA-256** of the token |
| Why that hash | passwords are low-entropy; the hash must be *slow* to brute-force | tokens are 256-bit random; slow hashing adds cost, not safety |
| Lifetime | DB session row, 30-day TTL (expiry enforced at lookup, rows swept) | until the row is deleted or `status` flips |
| Revocation | `delete from sessions where customer_id = …` — next request 401s, no deploy | `update partners set status='DISABLED'` — takes effect on the next request, no deploy |
| Identity downstream | customer id | the partner's service-account customer id |

## What we do

- [x] **No plaintext credentials at rest.** Passwords are PBKDF2; partner tokens are
  stored as SHA-256 and shown exactly once at creation. A database dump does not
  yield working credentials.
- [x] **No credentials in logs.** Log lines carry customer/partner *ids*, never
  tokens or passwords. (Grep discipline: `Authorization` appears nowhere in a log
  statement.)
- [x] **401 vs 403 distinguished.** 401 = unknown credential; 403 = known and
  refused (disabled partner). Integrators debugging at 2am get the truth.
- [x] **Uniform login errors.** Unknown email and wrong password return the same
  401 — the login endpoint doesn't confirm which emails have accounts.
- [x] **Constant-time password comparison** (in `Passwords`); token lookup is by
  hash equality in an index, which does not compare user input against a stored
  secret byte-by-byte.
- [x] **Revocation without deploy** for partners (the `status` column).

## What we defer, and to where

- [ ] **TLS** — assumed terminated upstream. The load balancer exists (nginx, since
  S7) but the lab speaks plaintext on localhost; terminating TLS there is config,
  not architecture, and stays deferred.
- [ ] **Rate limiting / lockout** — a wrong token today costs us one indexed SELECT;
  a determined guesser is S8's load-shedding conversation. Token entropy (256 bits)
  makes online guessing impractical regardless.
- [ ] **Scopes / permissions** — every partner can do everything a customer can.
  The first partner-only or admin-only endpoint forces a roles model; not invented
  before it's needed.
- [ ] **Token rotation ceremony** — supported mechanically (insert new row, delete
  old), but no overlapping-validity workflow or expiry. Documented, not built.
- [x] **Sessions hashed at rest with expiry** (since S8) — session tokens follow the
  partner-token rule: SHA-256 in the `sessions` table, 30-day TTL enforced at lookup,
  expired rows swept. A stolen backup yields no usable session. Still deferred:
  refresh/sliding expiry and a logout endpoint (delete-by-hash is one statement away).
- [ ] **Secrets management** — the demo seed prints fixed tokens for reproducibility.
  Real provisioning generates them and shows them once.
