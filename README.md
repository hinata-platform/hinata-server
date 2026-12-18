<p align="center">
  <img src=".github/assets/hinata_banner.svg" alt="Hinata Server" width="640">
</p>

<p align="center">
  <a href="https://github.com/hinata-platform/hinata-server/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/hinata-platform/hinata-server/actions/workflows/ci.yml/badge.svg"></a>
  <a href="LICENSE"><img alt="License: GPL-3.0" src="https://img.shields.io/badge/license-GPL--3.0-blue"></a>
</p>

# Hinata Server

Hinata is an open-source project management platform that you run on your own server.
This repository is its backend: a Spring Boot application with a REST API, backed by MongoDB.
People use it through the [Hinata app](https://github.com/hinata-platform/hinata-app)
(Android, iOS, web, macOS, Windows and Linux).

- Documentation for users and admins: [hinata.ahmadre.com](https://hinata.ahmadre.com)
- Changes: [CHANGELOG.md](CHANGELOG.md)

## Contents

- [What the server does](#what-the-server-does)
- [Requirements](#requirements)
- [Local development](#local-development)
- [Configuration](#configuration)
- [Running in production](#running-in-production)
- [Tests](#tests)
- [Project layout](#project-layout)
- [Contributing](#contributing)
- [License](#license)

## What the server does

- **Projects and issues.** Issue types, priorities, labels, an issue hierarchy, links between issues, watchers, attachments and comments with reactions.
- **Boards and sprints.** Agile boards, backlog, sprint planning and sprint reports.
- **Knowledge base.** Articles in spaces, with history.
- **Time tracking.** Work logs, timers and time reports. Approvals, budgets and billing are optional extras.
- **Absences and availability.** Time off, public holidays by region and calendar subscriptions (iCalendar).
- **Shift planning.** Events, shifts and who covers them (off by default).
- **Reports.** Dashboards, Gantt data, weekly summaries and issue exports as PDF, Word, Excel and XML.
- **E-mail.** Notifications by mail, and IMAP mailboxes that turn incoming mail into issues.
- **Push notifications** through the Hinata Connect gateway, so you do not need your own Firebase project.
- **Sign-in.** Local accounts, two-step verification (TOTP), SSO with OpenID Connect, OAuth 2.0, SAML 2.0 and LDAP, and sign-in with Apple and Google.
- **Git integration** with GitHub, GitLab and Bitbucket: branches, commits and pull requests show up on their issues.
- **MCP server** at `/mcp`, so AI assistants can work with projects and issues as the signed-in user.
- **Moderation.** Content reports, moderation cases and appeals.
- **Translated messages.** Errors and e-mails in English, German, Arabic, Spanish, French, Hindi, Japanese, Russian and Chinese.

## Requirements

| What | Version or notes |
| --- | --- |
| Java | 25 (the Gradle wrapper sets up the toolchain) |
| MongoDB | 8.x. Production runs a replica set, which shift planning needs for transactions. |
| Object storage | Any S3-compatible store, or Azure Blob Storage. SeaweedFS is bundled for Compose. |
| SMTP server | For account and notification e-mails. Mailpit is bundled for development. |
| Docker | For the development stack and the integration tests |

## Local development

The dev stack runs MongoDB (TLS with an X.509 client certificate), Mailpit and SeaweedFS in Docker.
You run the server itself from your IDE or with Gradle.

**1. Start MongoDB.** This creates local certificates, starts MongoDB and adds the database user.

```bash
./deploy/x509/setup-dev.sh
```

**2. Start Mailpit and SeaweedFS**, then create the storage bucket once.

```bash
COMPOSE_PROFILES=local-storage docker compose -f docker-compose.dev.yml up -d
COMPOSE_PROFILES=local-storage docker compose -f docker-compose.dev.yml run --rm seaweedfs-setup
```

**3. Run the server** with the `dev` profile.

```bash
export HINATA_JWT_SECRET="$(openssl rand -base64 64 | tr -d '\n')"
export HINATA_DATA_SECRET="$(openssl rand -base64 32)"
export HINATA_S3_ENDPOINT=http://localhost:8333
export HINATA_S3_ACCESS_KEY=hinata
export HINATA_S3_SECRET_KEY=hinata-dev-secret-0123456789abcdef
export HINATA_S3_ADDRESSING_STYLE=path
export HINATA_S3_SSE=AES256

SPRING_PROFILES_ACTIVE=dev ./gradlew bootRun
```

Generate the two secrets once and reuse them. The server cannot read data that was stored under a different `HINATA_DATA_SECRET`.

Once it runs:

| What | Where |
| --- | --- |
| API | <http://localhost:8080/api/v1> |
| API reference (Scalar) | <http://localhost:8080/docs> |
| OpenAPI spec | <http://localhost:8080/v3/api-docs> |
| Health | <http://localhost:8080/actuator/health> |
| Mailpit inbox | <http://localhost:8025> |

On first start, the app walks you through a setup wizard that creates the organisation and the first admin.
To start with sample data instead, set `HINATA_DEMO_SEED=true`. It adds an example workspace as long as there are no projects yet.

To debug, set `BOOTRUN_DEBUG_PORT` and attach your IDE to that port.

## Configuration

Everything is set through environment variables. [.env.example](.env.example) lists them with comments,
and the [configuration reference](https://hinata.ahmadre.com/en/configuration.html) explains each one.
Many settings (sign-in providers, mail ingest, Git apps) can also be changed later in the app's admin area.

The ones you will meet first:

| Variable | What it is for |
| --- | --- |
| `HINATA_BASE_URL` | Public URL of the API |
| `HINATA_WEB_BASE_URL` | Public URL of the web app, used for links in e-mails |
| `HINATA_JWT_SECRET` | Signs access tokens. Required, at least 64 bytes. |
| `HINATA_DATA_SECRET` | Master key for encrypted fields ([OpenFLE](https://ahmadre.github.io/openfle)). Required unless `HINATA_KMS_*` is set. |
| `HINATA_KMS_*` | Use OpenBao for the master key instead ([guide](https://hinata.ahmadre.com/en/encryption-keys.html)) |
| `HINATA_MONGODB_URI` | MongoDB connection string |
| `HINATA_MONGO_TLS_*` | Client certificate and trust store for MongoDB |
| `HINATA_MONGO_TRANSACTIONS` | Use transactions (needs a replica set) |
| `HINATA_STORAGE_PROVIDER` | `s3` (default) or `azure` |
| `HINATA_S3_*` | Endpoint, bucket, region and keys of the S3 store |
| `HINATA_AZURE_CONNECTION_STRING` | Azure Blob Storage, with `HINATA_STORAGE_PROVIDER=azure` |
| `HINATA_SMTP_*`, `HINATA_MAIL_FROM` | Outgoing mail |
| `HINATA_SETUP_*` | Skip the setup wizard and create the first admin from the environment |
| `HINATA_TRUSTED_PROXIES` | Your reverse proxies, so the server sees real client addresses |
| `HINATA_CORS_ALLOWED_ORIGINS` | Allowed origins for browser clients |
| `HINATA_DOCS_ENABLED` | API reference at `/docs` (on in dev, off in prod) |
| `HINATA_MCP_ENABLED` | Turns the MCP server on or off |
| `HINATA_SHIFTS_ENABLED` | Turns shift planning on |
| `HINATA_TIME_TRACKING_*` | Extended time tracking and its rules |
| `HINATA_GIT_*` | OAuth apps and webhook URL for the Git integration |
| `HINATA_PORT` | HTTP port (default 8080) |

## Running in production

The server ships as a Docker image: `ghcr.io/hinata-platform/hinata-server`.
CI publishes `latest` from `main` and a version tag for each release.

### Docker Compose

[docker-compose.yml](docker-compose.yml) runs the server, a MongoDB replica set (two data nodes and an arbiter) and, with the `local-storage` profile, SeaweedFS.

```bash
cp .env.example .env                        # then fill in the values
./deploy/generate-secrets.sh                # Mongo keyfile and suggested secrets
./deploy/x509/generate-certs.sh prod        # certificates for MongoDB
docker compose up -d mongo1 mongo2 mongo-arbiter
./deploy/x509/init-prod-user.sh             # database user for the server
docker compose up -d
```

To serve the web app as well, add the overlay:

```bash
docker compose -f docker-compose.yml -f docker-compose.app.yml up -d
```

Pin a server version with `HINATA_SERVER_TAG`.

### Kubernetes

Use the Helm chart from [hinata-platform/helm-charts](https://github.com/hinata-platform/helm-charts).

```bash
helm repo add hinata https://hinata.ahmadre.com/helm-charts
helm install hinata hinata/hinata --namespace hinata --create-namespace
```

The chart is also published as `oci://ghcr.io/hinata-platform/charts/hinata`.
The [Kubernetes guide](https://hinata.ahmadre.com/en/kubernetes.html) covers the values.

For the full picture (reverse proxy, TLS, storage, mail), read [self-hosting](https://hinata.ahmadre.com/en/self-hosting.html).

## Tests

```bash
./gradlew build     # compile and run all tests, as CI does
./gradlew test      # tests only
```

Integration tests start a throwaway MongoDB with Testcontainers. Without Docker they are skipped.
`HINATA_TEST_MONGO_IMAGE` picks a different MongoDB image.

Two tasks render output to look at in a browser:

- `./gradlew emailPreview` writes every e-mail template to `build/email-preview/`.
- `./gradlew exportPreview` writes a sample issue export to `build/export-preview/`.

## Project layout

```text
src/main/java/com/ahmadre/hinata/   one package per feature (issue, board, article, timetracking, shifts, mcp, ...)
src/main/resources/                 application*.yml, e-mail templates, translations
src/test/                           unit and integration tests
deploy/                             scripts for secrets, MongoDB certificates, SeaweedFS and OpenBao
tools/                              helper scripts for local end-to-end checks
docker-compose.yml                  production stack
docker-compose.dev.yml              local development stack
docker-compose.app.yml              adds the web app to the production stack
```

## Contributing

Bug reports, translations and pull requests are welcome.
Open issues and pull requests in the repository that owns the code: this one for the server,
[hinata-app](https://github.com/hinata-platform/hinata-app) for the app.
Run `./gradlew build` before you open a pull request.
More in the [contributing guide](https://hinata.ahmadre.com/en/contributing.html).

## License

GPL-3.0. See [LICENSE](LICENSE).
