# Changelog

All notable changes to Hinata Server are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project
adheres to [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added
- Review instance for the app stores: the demo seed now also runs under the
  `prod` profile when the `demo` profile is active too (`prod` alone still
  never seeds). It seeds only into an empty database or one it marked before
  (`demo_instance`), adds the accounts `reviewer` (member) and `moderator`
  (moderator, no administration) with passwords from
  `HINATA_DEMO_REVIEWER_PASSWORD` and `HINATA_DEMO_MODERATOR_PASSWORD`
  (the admin's from `HINATA_DEMO_ADMIN_PASSWORD`; all three required under
  `prod`), turns on sign-in with Apple and Google without approval and keeps
  self-registration off. Every account that joins becomes a member of the
  projects in `HINATA_DEMO_JOIN_PROJECTS`. The workspace is rebuilt on
  `HINATA_DEMO_RESET_CRON` (zone `HINATA_DEMO_RESET_ZONE`) instead of on a
  restart; the rebuild waits while a review account was active in the last
  90 minutes, at most a day, and revokes the Apple grants of every account it
  removes. Seeded addresses use `HINATA_DEMO_EMAIL_DOMAIN`. Every five
  minutes the two review accounts are put back the way reviewers find them
  (there, with the configured password, without two-step verification), and
  the rebuild keeps OpenFLE's key and field collections.
- `UserJoinedEvent`: published when a first sign-in with Apple, Google or SSO
  creates an account without approval, or completes an invitation with one
  of them.
- Linking Apple or Google from the sign-in: a sign-in with Apple or Google
  whose address belongs to an account it is not linked to now answers 403
  `ssoAccountNotLinked` with `details.linkPledge`, a single-use code that
  counts for ten minutes. It is bound to the app that started the sign-in:
  the native endpoint hands one out only with `linkChallenge` (an S256
  challenge), and `POST /api/v1/auth/login` and `POST /api/v1/auth/2fa` take
  it back as `linkPledge` only together with the matching `linkVerifier`.
  Once the sign-in with the account's own password is complete, second step
  included, the provider is linked to that account only, and the answer says
  `linkedProvider`, or `linkRefused` (`expired`, `notOffered`,
  `linkedElsewhere`, `alreadyLinked`, `linkNotAllowed`, `failed`) when nothing
  was. A sign-in through the directory, or a second step after Apple or
  Google, links nothing. The browser path sends the pledge back to the
  sign-in that started it with `linkPledge` and `linkProvider`. Accounts a
  directory decides about (made by OIDC, SAML or LDAP, or bound to it by
  their address), accounts without a password and servers with local sign-in
  off get no pledge; `details.link` (browser: `linkBlocked`) names why.
  Nothing is ever linked by the address alone.
- Apple addresses count as confirmed only where Apple says so
  (`email_verified`), as Google's already did.

### Changed
- OpenFLE 1.3.0. The entries of `openfle_fields` carry a seal; the entries
  written by 1.2 are sealed as they are on the first start. The data key
  rotation (`HINATA_KMS_ROTATE_DATA_KEYS`) leaves out the key of the scope
  `openfle/register`, which seals these entries and encrypts no values.
- **Breaking:** `POST /api/v1/me/email-change` asks for the account's
  password, or, for an account without one, a code from an authenticator set
  up before the current session (`password` or `totpCode` in the body), as
  linking Apple or Google does. Without it the server answers 400
  `error.me.confirmationRequired` and names the method in `details.methods`;
  a wrong one gets 403 `error.me.confirmationFailed`, too many 429
  `error.auth.tooManyAttempts`; an account with neither gets 409
  `error.me.confirmationUnavailable`. `error.me.emailUnchanged` comes before
  the confirmation, `error.user.emailInUse` only after a valid one. Apps
  before this change show the error instead of starting the change. Changes
  requested before the update can still be confirmed from their mail for 24
  hours
- **Breaking:** `POST /api/v1/auth/reset/accept` takes `code` for an account
  with an authenticator (a code from it or a recovery code). The link proves
  the mailbox only: without the code the server answers 400
  `error.me.passwordResetCodeRequired`, a wrong one 403
  `error.me.passwordResetCodeInvalid`, and nothing changes, neither the
  password nor any session. Apps before the matching release show that
  message; such an account resets its password with an updated app. The
  plain web reset form points those accounts to the app. Wrong codes have a
  counter of their own, so they never lock the owner's sign-in; each one is
  audited and the owner is told. Every reset now records
  `PASSWORD_RESET_COMPLETED`, tells the person, re-checks that local sign-in
  is on, and spends its link exactly once
- Wrong answers are counted per account wherever something the account has is
  asked again: confirming a link or an address change, the current password
  when it is changed, the code to turn two-factor off or to renew recovery
  codes, and the code that completes a sign-in. The code at sign-in has its
  own counter, so guessing inside a session does not lock the sign-in, and
  codes count apart from the password, so a right password does not clear
  wrong codes. Past
  the sign-in thresholds these answer 429 `error.auth.tooManyAttempts` until
  the lockout ends; tries during a lockout do not extend it. A sign-in
  challenge issued before the password changed no longer completes, and a
  person suspended in between is refused at the code
- Recovery codes are accepted with or without their dash, and a code is spent
  in one step, so two requests cannot both use it
- Administrators change their own address in their account, not in the user
  administration (400 `error.user.cannotChangeOwnEmailHere`)
- While administrator approval is on for the instance (`requireAdminApproval`),
  every first sign-in through OpenID Connect, OAuth2, SAML or LDAP waits for an
  administrator too, also when the provider lets its people in or the address
  is in its allowed domains. Those provider settings apply only while approval
  is off. Accounts that exist already are not affected. Check the setting
  before the update if your SSO provider is meant to let people in directly
- Push tokens of devices are stored encrypted and are still found by token
  (OpenFLE 1.2.0, searchable fields). Update with old and new server never
  running at the same time: the Helm chart and the Compose files already
  replace the instance
- **Breaking:** push tokens stored in plaintext are no longer read. Coming
  from a build before commit `dc443592`, start that build once first: its
  first start encrypts the tokens already stored
- `HINATA_KMS_ROTATE_DATA_KEYS` also changes the key of the searchable fields,
  in two steps. Until the server finishes on its own (about twice
  `openfle.key-cache-ttl`, ten minutes by default), registering or removing a
  push token answers 503 with `Retry-After`; sending pushes keeps working
- **Breaking:** plaintext and the formats from before OpenFLE are no longer
  read in encrypted fields (`openfle.plaintext-read` is `reject`). Coming
  from 1.0.0, start a build of commit `eed6169` once first: it carries every
  stored value over at its first start
- `HINATA_KMS_ROTATE_DATA_KEYS` rotates every data key once: set it to a new
  label (for example the date), and the next start makes new data keys,
  encrypts the stored values again and deletes the old keys. A label that ran
  before is skipped
- **Breaking:** the server no longer starts without a master key for the
  secrets it stores in MongoDB. Set `HINATA_DATA_SECRET` (Base64 of 32 bytes)
  or a key service (`HINATA_KMS_*`)
- **Breaking:** the server no longer starts without `HINATA_JWT_SECRET`, with
  the old example value, or with fewer than 64 bytes. The built-in default is
  gone
- Field encryption now uses OpenFLE: every value is encrypted with a data key,
  and the data keys are wrapped with the master key

### Removed
- `HINATA_GIT_TOKEN_SECRET` and the token secret in the admin area. Git tokens
  and webhook secrets are protected by the field encryption like every other
  stored secret

### Added
- Sign in with Apple and Google, through Hinata Connect. Off until an
  administrator turns it on under Sign-in (`socialAppleEnabled`,
  `socialGoogleEnabled`); Google needs Apple on as well. The server must be
  connected to Hinata Connect with its domain verified there. With
  administrator approval on, first sign-ins wait for an administrator; with
  allowed domains set, only Google accounts of those domains come in without
  waiting.
  An address that already has an account is never taken over: people link
  Apple or Google from inside their account, confirmed with their password
  (or, without one, their 2FA code). An account that came in with Apple or
  Google can set a password through "Forgot password". Deleting an account
  revokes its grant at Apple. Mail to Apple relay addresses goes out only once
  Connect confirms the sender is registered with Apple
- OpenBao Transit as key service for the master key
  (`HINATA_KMS_PROVIDER=openbao`, `HINATA_KMS_ADDRESS`, AppRole, Kubernetes or
  token sign-in). While `HINATA_DATA_SECRET` is also set, the server moves
  every data key to OpenBao at the start; `HINATA_KMS_PROVIDER=local` goes
  back. After a Transit key rotation the data keys are wrapped again at the
  next start
- Compose profile `kms` with a bundled OpenBao: `./deploy/openbao/setup.sh`
  sets it up (static seal, TLS, a policy limited to the key `hinata`, AppRole)
  and `./deploy/openbao/smoke-test.sh` checks the whole setup
- Pluggable object-storage backends behind `HINATA_STORAGE_PROVIDER`:
  `s3` (bundled MinIO, AWS S3, Google Cloud Storage interop, Cloudflare R2,
  DigitalOcean Spaces, …) and `azure` (Azure Blob Storage via its native API,
  configured with `HINATA_AZURE_CONNECTION_STRING`; presigned downloads are
  SAS URLs)
- `HINATA_S3_ADDRESSING_STYLE` (`auto` | `virtual-host` | `path`) for
  providers that need an explicit S3 URL addressing style
- The bundled MinIO service now sits behind the compose `local-storage`
  profile. **Deployment note:** existing stacks must add
  `COMPOSE_PROFILES=local-storage` to `.env` (as `.env.example` now does)
  to keep running the bundled MinIO; all `HINATA_S3_*` variables are
  overridable in compose instead of the endpoint being fixed to `minio:9000`
- `hinata.scheduling.enabled` (default `true`) switches the scheduled jobs
  off. Only the test suite sets it to `false`, so cached test contexts no
  longer run jobs against MongoDB containers that are already stopped

## [1.0.0] - 2026-06-11

### Added
- Projects with configurable workflow states and atomic issue numbering
- Issues: types, priorities, tags, subtasks, dependencies, watchers,
  attachments (S3/MinIO), comments, full-text search with pagination
- Agile boards spanning multiple projects, sprints, WIP limits
- Time tracking work items with activity types; timesheet aggregation
- Gantt read model with progress derived from estimates vs. spent time
- Reports: issues by state/priority/assignee, created vs. resolved,
  time per project/activity
- Dashboard aggregation: today's tasks, project completion, 30-day
  performance ranking, 7-day focus tracker
- Knowledge base with hierarchical Markdown articles
- Notifications: persistent in-app + asynchronous HTML e-mails (SMTP/Mailpit)
- E-mail-to-ticket ingestion via IMAP polling
- First-run setup wizard API with optional `HINATA_SETUP_*` auto-completion
- Runtime admin settings (SSO, e-mail ingest, push) stored in MongoDB,
  hot-reloaded without restart
- SSO: OpenID Connect, OAuth 2.0, SAML 2.0 (IdP metadata), LDAP bind
  authentication; Kerberos/CAS configuration stubs
- Security: HS512 JWT pairs, BCrypt-12, DB-backed login blocking, bucket4j
  rate limiting, hardened headers, strict-by-default authorization
- `/api/v1/meta` version gate and feature flags for the Flutter app
- Docker image (multi-stage, non-root), docker-compose with MongoDB replica
  set (2 nodes + arbiter), MinIO and Mailpit; GitHub Actions CI with GHCR push
