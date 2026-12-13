<!-- Logo -->
<p align="center">
  <img src=".github/assets/hinata_banner.svg" alt="Hinata Server" width="640">
</p>

<!-- Tagline -->
<p align="center">
  <b>Open-source, self-hosted project-management server — the backend of <a href="https://github.com/Ahmadre/Hinata">Hinata</a>.</b><br>
  <sub>Spring Boot 4 · Java 25 · MongoDB · no user, team or board limits, ever.</sub>
</p>

<!-- Badges -->
<p align="center">
  <img alt="Spring Boot" src="https://img.shields.io/badge/Spring%20Boot-4.2-6DB33F?style=for-the-badge&logo=springboot&logoColor=white">
  <img alt="Java" src="https://img.shields.io/badge/Java-25-ED8B00?style=for-the-badge&logo=openjdk&logoColor=white">
  <img alt="MongoDB" src="https://img.shields.io/badge/MongoDB-replica%20set-47A248?style=for-the-badge&logo=mongodb&logoColor=white">
  <img alt="Docker" src="https://img.shields.io/badge/Docker-compose-2496ED?style=for-the-badge&logo=docker&logoColor=white">
  <a href="https://github.com/hinata-platform/helm-charts"><img alt="Helm chart" src="https://img.shields.io/badge/Helm-chart-0F1689?style=for-the-badge&logo=helm&logoColor=white"></a>
  <img alt="License" src="https://img.shields.io/badge/License-GPL%203.0-D9A032?style=for-the-badge&logo=gnu&logoColor=white">
  <a href="https://hinata-platform.github.io"><img alt="Documentation" src="https://img.shields.io/badge/Documentation-hinata--platform.github.io-D9A032?style=for-the-badge&logo=readthedocs&logoColor=white"></a>
</p>

<p align="center">
  <b>📖 Full documentation &amp; self-hosting guide: <a href="https://hinata-platform.github.io">hinata-platform.github.io</a></b> — bilingual (EN&nbsp;/&nbsp;DE)
</p>

<p align="center">
  <a href="https://hinata-platform.github.io"><b>Docs</b></a> ·
  <a href="#-features">Features</a> ·
  <a href="#-security">Security</a> ·
  <a href="#-quick-start-production">Quick start</a> ·
  <a href="#-kubernetes-helm">Kubernetes</a> ·
  <a href="#-local-development">Development</a> ·
  <a href="#-configuration">Configuration</a> ·
  <a href="#-api">API</a> ·
  <a href="#-ai--mcp-server">AI / MCP</a> ·
  <a href="#-git-integration">Git integration</a> ·
  <a href="#-license">License</a>
</p>

---

## ✨ Features

| Feature | Details |
| --- | --- |
| 📁 **Projects** | per-project workflows, issue numbering (`ASTA-42`), reusable project labels |
| 🐛 **Issues** | types, priorities, labels, **3-level hierarchy** (epic → story/task/bug → subtask), dependencies, attachments (S3), **soft-delete archiving** with role-gated hard delete |
| 💬 **Comments** | threaded replies with reply counts &amp; sorting, emoji **reactions**, pinning, **voice notes** (S3 audio), real-time (SSE) updates |
| 📋 **Agile boards** | columns mapped to workflow states, WIP limits, backlog, swimlanes (epic / assignee / subtask) |
| 🏃 **Sprints** | plan / start / complete, capacity &amp; story points, burndown report |
| ⏱️ **Time tracking** | work items with activity types + weekly timesheets |
| 📈 **Gantt** | read model (start/due dates, dependencies, progress) |
| 📑 **Reports** | burndown, velocity, cycle time; state/priority/assignee distributions, created vs. resolved |
| 📊 **Dashboard** | today's tasks, completion, ranking, tracker |
| 📚 **Knowledge base** | hierarchical Markdown articles, global or per project, team/project access control, smart links |
| 📎 **Attachments** | S3 storage (bundled SeaweedFS or any S3/Azure store), presigned downloads, **live (SSE)** add/remove events |
| 🔔 **Notifications** | in-app + e-mail (SMTP); **push via the [Hinata Connect gateway](#-hinata-connect-gateway)** (no per-server Firebase); sprint lifecycle, due-date reminders, mentions &amp; e-mail ingest |
| 📨 **E-mail → ticket** | multi-connection **IMAP** ingest (managed at runtime) with attachments; **reply** to e-mail-created issues straight from the app |
| 🔐 **Auth** | local credentials, **self-registration + e-mail verification**, forgot-password, optional admin approval, **2FA (TOTP)**, session management, GDPR export/delete |
| 🔑 **SSO** | OpenID Connect, OAuth 2.0, SAML 2.0, LDAP — configured at runtime |
| 🤖 **AI / MCP server** | built-in **Model Context Protocol** endpoint (`/mcp`) — see [AI / MCP](#-ai--mcp-server) |
| 🧙 **Setup wizard** | first-run flow, or fully automated via `HINATA_SETUP_*` |

---

## 🛡️ Security

> Hardened by default and mapped to the OWASP Top 10.

- 🔐 Stateless **JWT (HS512)** with short-lived access + refresh tokens; refresh tokens are rejected for API access
- 📱 Optional **two-factor auth (TOTP)** with a login challenge, plus per-user **session management** (revocable, `sid`-claimed)
- 🔑 **BCrypt** (strength 12) password hashes, minimum 10-character passwords
- 🚧 Database-backed login blocking (survives restarts) + **bucket4j** rate limiting per client IP (strict budget on `/auth/**`, dedicated budget on `/mcp`)
- 🛂 Strict authorization by default; `/api/v1/admin/**` requires `ADMIN`, and the `/mcp` chain is isolated (a Personal Access Token can never reach the REST API)
- 🧱 Hardened headers (HSTS, CSP, no-referrer), **localized** stable JSON errors without stack traces, regex-escaped search input
- 📎 Content-type &amp; size-validated uploads with randomized S3 object keys, presigned downloads
- 🙈 Secrets are write-only in the admin API (never echoed back)

---

## 🌍 Localized error messages

Error messages are resolved server-side from `messages.properties` (English,
default) and `messages_de.properties`, keyed off the client's `Accept-Language`
header — so a German client receives German errors without any hardcoded strings
in the app.

```mermaid
sequenceDiagram
    participant App as 📱 Hinata App
    participant Srv as ☕ Hinata Server
    App->>Srv: request · Accept-Language: de
    Note over Srv: ApiException("error.project.notMember")
    Srv->>Srv: MessageSource resolves key → de
    Srv-->>App: 403 { "message": "Kein Mitglied dieses Projekts" }
```

---

## 🚀 Quick start (production)

```bash
cp .env.example .env
./deploy/generate-secrets.sh   # creates Mongo keyfile + prints secrets for .env
docker compose up -d
```

This starts the server, a MongoDB **replica set (2 data nodes + 1 arbiter)**,
SeaweedFS and Mailpit. Point the Hinata app at `HINATA_BASE_URL` and complete the
in-app setup wizard (or set `HINATA_SETUP_AUTO_COMPLETE=true`).

---

## ☸️ Kubernetes (Helm)

Running Kubernetes? Use the official Helm chart from
[hinata-platform/helm-charts](https://github.com/hinata-platform/helm-charts) instead of
Docker Compose. It installs the server, the web app, MongoDB with TLS and X.509 sign-in and
SeaweedFS, and it creates the secrets, certificates, replica set and bucket on its own.

```bash
helm repo add hinata https://hinata.ahmadre.com/helm-charts
helm install hinata hinata/hinata --namespace hinata --create-namespace \
  --set serverUrl=https://api.example.com \
  --set appUrl=https://hinata.example.com \
  --set ingress.enabled=true
```

The step-by-step guide with backups, Argo CD / Flux and external MongoDB or S3 is in the
documentation: [Kubernetes and Helm](https://hinata.ahmadre.com/en/kubernetes.html).

---

## 🛠️ Local development

```bash
COMPOSE_PROFILES=local-storage docker compose -f docker-compose.dev.yml up -d   # Mongo, Mailpit, SeaweedFS
COMPOSE_PROFILES=local-storage docker compose -f docker-compose.dev.yml run --rm seaweedfs-setup
HINATA_MONGODB_URI="mongodb://localhost:27017/hinata?replicaSet=rs0&directConnection=true" \
HINATA_S3_ENDPOINT=http://localhost:8333 HINATA_S3_ADDRESSING_STYLE=path HINATA_S3_SSE=AES256 \
HINATA_S3_ACCESS_KEY=hinata HINATA_S3_SECRET_KEY=hinata-dev-secret-0123456789abcdef \
./gradlew bootRun
```

- 📬 Mailpit UI: <http://localhost:8025> · 🪣 SeaweedFS S3: <http://localhost:8333> (credentials required)
- ✅ Run tests: `./gradlew build`

---

## ⚙️ Configuration

All settings are environment variables — see [.env.example](.env.example).
Runtime settings (SSO, e-mail ingest, push) live in MongoDB and are managed from
the app's admin area; changes apply **without restart**.

<details>
  <summary><b>📋 Environment variables</b></summary>

<br>

| Variable | Purpose |
| --- | --- |
| `HINATA_BASE_URL` | Public URL (JWT issuer, SSO redirects) |
| `HINATA_JWT_SECRET` | HS512 secret of at least 64 bytes: `openssl rand -base64 64`. Required: the server does not start without it. |
| `HINATA_DATA_SECRET` | Master key for secrets stored in the database (2FA secrets, SMTP/IMAP/SSO/LDAP/Git provider passwords, the push gateway secret), AES-256-GCM. Base64 of at least 32 bytes: `openssl rand -base64 32`. The server needs this or a key service (`HINATA_KMS_*`), otherwise it does not start. **It can't be removed or changed afterwards without making those values unreadable**, unless the key service has taken over — see [Encryption keys](#-encryption-keys). |
| `HINATA_KMS_*` | Key service for the master key (OpenBao Transit): `PROVIDER` (`local` or `openbao`), `ADDRESS`, `CA_CERT`, `TRANSIT_MOUNT`, `KEY_NAME`, `AUTH` (`approle`, `kubernetes` or `token`) and its settings — see [Encryption keys](#-encryption-keys) |
| `HINATA_MONGODB_URI` | Mongo connection string |
| `HINATA_SMTP_*` | Outbound mail (Mailpit in dev) |
| `HINATA_STORAGE_PROVIDER` | Object storage backend: `s3` (default) or `azure` — see [Object storage](#️-object-storage) |
| `HINATA_S3_*` | S3-compatible storage: endpoint, keys, bucket, region, addressing style |
| `HINATA_AZURE_CONNECTION_STRING` | Azure Blob Storage connection string (with `provider=azure`) |
| `HINATA_APP_MIN_VERSION` | Force-update gate for the app |
| `HINATA_PRIVACY_POLICY_URL` | Privacy policy link served to the app |
| `HINATA_SETUP_*` | Optional non-interactive first-run setup |
| `HINATA_RATE_LIMIT_*` | Rate limiting &amp; brute-force thresholds (incl. `…_MCP`) |
| `HINATA_MCP_ENABLED` | Master switch for the built-in MCP server — see [AI / MCP](#-ai--mcp-server) |
| `HINATA_TIME_TRACKING_*` | Extended time tracking: the `advanced_time_tracking` master switch (off by default) and the policies behind it |
| `HINATA_GATEWAY_BASE_URL` | Hinata Connect gateway for push + universal links (defaults to the shared gateway) |
| `HINATA_GIT_*` | Git integration OAuth apps, public API base &amp; token-encryption secret — see [Git integration](#-git-integration) |

</details>

---

## 🔐 Encryption keys

Secrets in the database are encrypted with data keys, and the data keys with a
master key. The master key can come from one of three places:

| Way | Set | Good for |
| --- | --- | --- |
| Key from the environment | `HINATA_DATA_SECRET` | Trying Hinata out, small installations |
| Bundled OpenBao | `./deploy/openbao/setup.sh` (Compose) or `kms.openbao.enabled` (Helm) | Installations that want the master key out of the server's environment |
| Your own OpenBao or Vault-compatible Transit | `HINATA_KMS_PROVIDER=openbao`, `HINATA_KMS_ADDRESS`, … | Operators who already run a key service |

We recommend a key service: the master key then never leaves OpenBao, and
Hinata only asks it to wrap and unwrap data keys.

**Bundled OpenBao with Docker Compose.** Run once, next to `.env`:

```bash
./deploy/openbao/setup.sh
docker compose up -d
```

The script creates OpenBao's unseal key and TLS certificate in
`deploy/openbao/secrets/`, starts OpenBao (profile `kms`), sets up Transit, a
policy that only allows wrapping and unwrapping with the key `hinata`, and an
AppRole for the server, revokes the root token and adds the settings to `.env`.
It prints a recovery key once: keep it offline. OpenBao unseals itself after a
restart. Back up the volume `openbao-data` together with
`deploy/openbao/secrets/unseal-1.key`, but keep the two copies apart: whoever has
both can read the master key.

**Moving over.** With both `HINATA_DATA_SECRET` and the key service set, the
server wraps new data keys with OpenBao and moves the existing ones at the next
start. Once that start is through, `HINATA_DATA_SECRET` can be removed. To go
back, set `HINATA_KMS_PROVIDER=local` while both are still set.

`./deploy/openbao/smoke-test.sh` runs the whole setup in a throwaway copy of the
stack and checks it.

---

## 🗄️ Object storage

Attachments, avatars, voice notes and inline images live in an object store.
Hinata supports two backends, selected with `HINATA_STORAGE_PROVIDER`:

- **`s3`** (default) — any S3-compatible store: the **bundled SeaweedFS**,
  **AWS S3**, **Google Cloud Storage** (S3-interoperable XML API with HMAC
  keys), **Cloudflare R2**, **DigitalOcean Spaces**, Hetzner Object Storage, …
- **`azure`** — **Azure Blob Storage** via its native API (Azure does not speak
  the S3 protocol). Configure `HINATA_AZURE_CONNECTION_STRING` with an
  account-key connection string; `HINATA_S3_BUCKET` is used as the container
  name.

The bundled [SeaweedFS](https://github.com/seaweedfs/seaweedfs) (Apache-2.0,
pinned to 4.48) is attached to the compose `local-storage` profile
(`COMPOSE_PROFILES=local-storage`, the default in `.env.example`). It runs with
everything it offers turned on: credentials are required (an identity limited
to the one bucket, and an admin identity only the setup job uses), every
object is encrypted with SSE-S3 under `SEAWEEDFS_SSE_KEK`, which never touches
the data volume, requests between its parts are signed, and only the server
reaches it over the stack network. **Keep a copy of `SEAWEEDFS_SSE_KEK` apart
from the server: without it nothing stored can be read again.** The setup
job makes SSE-S3 the bucket default, and `HINATA_S3_SSE=AES256` makes the server
ask for it on every object it writes or copies as well. To use an
external store, clear `COMPOSE_PROFILES` and set the provider variables —
ready-to-copy examples for AWS, GCS and Azure are in
[.env.example](.env.example). The bucket/container is created automatically on
first upload; presigned/SAS download URLs expire after 10 minutes.

> ⚠️ Switching providers does not migrate existing objects. Copy the bucket
> contents first (`rclone sync`, `aws s3 sync`, `azcopy`) if the instance already
> holds data. Instances on the earlier bundled MinIO move with the same tool:
> start SeaweedFS beside it, `rclone sync` with
> `--s3-server-side-encryption AES256`, compare counts, then point the server at
> SeaweedFS. Object keys stay the same, so nothing in the database changes.

---

## 🌐 API

REST under `/api/v1`. Public endpoints:

```text
/meta · /setup/status · /setup · /auth/login · /auth/refresh
/auth/sso/providers · /actuator/health
```

Everything else requires a bearer token. Attachment changes stream in real time
over **Server-Sent Events** at `/api/v1/issues/{issueId}/attachments/stream`;
comment threads (new comments, edits, reactions, deletes) stream likewise.

---

## 🤖 AI / MCP server

Hinata embeds a **Model Context Protocol** server so AI assistants (Claude,
editors, agents) can work with your tracker directly. It's a Spring AI
**Streamable-HTTP** endpoint at `/mcp` exposing ~40 tools across projects,
issues &amp; hierarchy, comments, boards &amp; sprints, time tracking, the knowledge
base, people/teams, notifications and search — plus higher-level prompts
(`triage_issue`, `sprint_standup`). Every tool runs **as the authenticated user
and through the same ACLs** as the REST API, so it can never see or change more
than that user could.

Two auth methods, both confined to the `/mcp` security chain:

| Method | For | How |
| --- | --- | --- |
| **Personal Access Token** | scripts, a single user's client | issue a scoped `hn_pat_…` token (hashed at rest) and send it as a bearer |
| **OAuth 2.1** | MCP clients that self-register | dynamic client registration + authorize/token, advertised via RFC 9728/8414 `/.well-known/…` metadata and a consent screen |

Toggle the whole feature with `HINATA_MCP_ENABLED`; the `/mcp` transport is rate
limited independently (`HINATA_RATE_LIMIT_MCP`, default 120/min).

---

## 🛰️ Hinata Connect gateway

Push notifications and universal links are relayed through a central **Hinata
Connect gateway**, so the single published client app can serve many self-hosted servers
and self-hosters need **no Firebase of their own**. The server registers itself
with the gateway on boot; per-server FCM/firebase-admin lives in the gateway,
not in each server. Override the gateway with `HINATA_GATEWAY_BASE_URL` (default
`https://connect.hinata.ahmadre.com`) to run your own.

---

## 🔗 Git integration

Connect each project to **one or more** repositories on **GitHub, GitLab or
Bitbucket** (e.g. an app + a server repo tracked by the same project).
The server brokers a real OAuth flow, registers a signed webhook, and turns
inbound push / pull-request / CI events into per-issue development info
(branches, commits, PR/MRs, build status) — plus **smart commits** and
**status automation**. Nothing is emulated: an event only lands when its
signature verifies against the secret stored when the repo was connected.

### Operator setup (one-time, platform-wide)

Register **one OAuth app per provider** and give the server its credentials —
either in the app's **Admin area → Git integration** (stored in Mongo, **DB
overrides env**, secrets write-only) or via environment. Both the OAuth callback
and the webhooks must be reachable from the provider, so set a **public API
base** (`HINATA_GIT_WEBHOOK_BASE_URL`, e.g. `https://<host>/api/v1`); it falls
back to `HINATA_BASE_URL` + `/api/v1`. Register this callback at each provider:

```text
<public-api-base>/git/oauth/callback
```

<details>
  <summary><b>📋 Git environment variables</b></summary>

<br>

| Variable | Purpose |
| --- | --- |
| `HINATA_GIT_GITHUB_CLIENT_ID` / `…_SECRET` | GitHub OAuth app credentials |
| `HINATA_GIT_GITLAB_CLIENT_ID` / `…_SECRET` | GitLab OAuth app credentials |
| `HINATA_GIT_BITBUCKET_CLIENT_ID` / `…_SECRET` | Bitbucket OAuth consumer credentials |
| `HINATA_GIT_WEBHOOK_BASE_URL` | Public API base for the OAuth callback **and** webhook registration |
| `HINATA_GIT_TOKEN_SECRET` | Key for the Git access tokens and webhook secrets stored at rest (AES-256-GCM), at least 32 characters, e.g. `openssl rand -base64 48`. **There is no default: without it Git connections are switched off.** Values stored by older versions are carried over on the first start with it set. Changing it later makes stored values unreadable, and those projects have to reconnect. |

</details>

### OAuth flow (server-brokered)

```mermaid
sequenceDiagram
    participant App as 📱 App
    participant Srv as ☕ Server
    participant Prov as 🐙 Provider
    App->>Srv: POST /projects/{id}/git/oauth/start
    Srv-->>App: authorize URL + session state (Mongo, TTL 15m)
    App->>Prov: open consent (browser)
    Prov->>Srv: GET /git/oauth/callback?code&state  (public)
    Srv->>Prov: exchange code → token (stored AES-GCM)
    App->>Srv: poll GET /git/oauth/session/{state} → AUTHORIZED
    App->>Srv: owners → repos → connect (registers webhook)
```

Self-managed **GitHub Enterprise / GitLab / Bitbucket Data Center** skip OAuth:
`POST /projects/{id}/git/connect-token` with a repo URL + personal access token.

### Webhooks

On connect the server registers a hook (`push`, `create`, PR/MR, CI) pointing at
a **public**, signature-verified receiver, signed with a **per-project** secret:

| Provider | Endpoint | Verification |
| --- | --- | --- |
| **GitHub** | `POST /git/webhooks/github` | HMAC-SHA256 over the raw body (`X-Hub-Signature-256`) |
| **GitLab** | `POST /git/webhooks/gitlab` | token compare (`X-Gitlab-Token`) |
| **Bitbucket** | `POST /git/webhooks/bitbucket` | shared secret in the URL (`?secret=…`) |

The receiver finds the project by repo, verifies the secret, then links the event
to issue keys (`ASTA-42`): a **branch** by the key in its name, a **commit** by the
key(s) in its **message**, a **PR/MR** by its title or source branch. A commit is
never linked to an issue merely because it rides on that issue's branch.

Every commit's side effects — smart commits and the commit-pushed transition — are
applied **exactly once**, guarded by a small ledger (`git_processed_commits`). This
matters because providers redeliver webhooks, and the same commit is re-listed
whenever a feature branch is merged into the default branch; without the guard each
redelivery would re-post every comment and re-log every worklog.

### Automation &amp; smart commits

Configured per project against **that project's** workflow states:

| Trigger | Rule |
| --- | --- |
| **Branch created** (`create` / `push` with a new ref) | move the issue (e.g. → *In Progress*) |
| **Commit pushed** referencing the key (any branch) | move the issue |
| **PR/MR opened** | move the issue (e.g. → *In Review*) |
| **PR/MR merged** | move the issue (e.g. → *Done*) |

Automation only ever moves an issue **forward** in the workflow, never backward —
so a late commit can't drag an *In Review* / *Done* issue back to *In Progress*.

**Smart commits** — trailers in a commit message act on the referenced issue:
`ASTA-42 #comment shipped` adds a comment, `#time 2h 30m` logs work, and any
other `#word` transitions the issue.

> 🔒 Access tokens and per-connection webhook secrets are AES-GCM-encrypted at
> rest and never returned by the API. A project can connect **several** repos;
> automation rules + branch template are shared project-wide, while each repo
> keeps its own token, webhook and default branch. Only work pushed to a
> **connected** repo surfaces on the project's issues.

---

## 🔁 CI/CD

GitHub Actions ([.github/workflows/ci.yml](.github/workflows/ci.yml)) runs tests
on every push/PR and publishes the Docker image to **GHCR** on `main` and
version tags.

---

## 📄 License

**GPL-3.0** — see [LICENSE](LICENSE).

<p align="center"><sub>Made with 🍯 by Rebar Ahmad</sub></p>

