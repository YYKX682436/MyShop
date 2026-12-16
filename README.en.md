# MyShop

[中文](README.md)

MyShop is an open-source digital-goods store with online purchases, payments, automated delivery, and administration. The project is actively maintained. Questions and suggestions are welcome through [Issues](https://github.com/YYKX682436/MyShop/issues); please do not post passwords, keys, customer data, or private deployment configuration.

The source and license boundary is recorded in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). Orion Key is the primary code baseline; ACG-Faka is used only for behavior and UI design reference. This repository does not run PHP or copy ACG runtime code.

## Features

- Storefront: products/specifications, guest/member direct purchase, Alipay/WeChat payment, single-order payment results, and card-key display/export.
- Admin: products, categories, card pools, orders, users, membership levels, site settings, operation logs, and payment-channel management.
- Operations: supplier integration, subsites, customer support, announcements, and media management.
- Client: an Android WebView app; see the [Android guide](apps/android/README.md).
- Payments: extensible `PaymentProvider` SPI with an Epay-compatible provider for Alipay and WeChat Pay.
- Data: PostgreSQL with versioned Flyway migrations; non-test `ddl-auto=validate`; no `data.sql` seed path.
- Security: BCrypt, HttpOnly session cookie plus CSRF double-submit protection, trusted-proxy IP resolution, and high-entropy browser-session ownership for guest orders.
- Delivery: per-line PostgreSQL `FOR UPDATE SKIP LOCKED`; every pool is checked before any mutation, and one shortage rolls back the whole delivery.

The storefront uses CNY pricing.

## Layout

```text
apps/api/       Spring Boot API, services, Flyway migrations, and tests
apps/web/       Next.js storefront/admin
apps/android/   Android WebView app
docs/           payment SPI and deployment runbook
Caddyfile       Compose reverse proxy
docker-compose.shared-server.yml
```

## Release and verification

Ordinary commits and pushes do not start a release. Maintainers manually run GitHub Actions and deployment when needed. See [the shared-server deployment runbook](docs/DEPLOYMENT-SHARED-SERVER.md) and [independent regression tests](docs/TESTING.md).

## Administrator bootstrap

The application does not create `admin/123456` or log administrator passwords. Before first startup, set the variables for an ordinary administrator or a super administrator as needed:

```text
BOOTSTRAP_ADMIN_USERNAME
BOOTSTRAP_ADMIN_EMAIL
BOOTSTRAP_ADMIN_PASSWORD   # 6-72 printable ASCII characters

BOOTSTRAP_SUPER_ADMIN_USERNAME
BOOTSTRAP_SUPER_ADMIN_PASSWORD  # 6-72 printable ASCII characters
```

After logging in, remove the bootstrap password variables. An existing super administrator is not reset when environment variables change; passwords are stored as BCrypt hashes.

## Order access and delivery invariants

A guest order is owned by the browser's `session_token`, which the frontend sends automatically as `X-Session-Token` throughout that browser session. A signed-in order is accessible only to its owner. Order details, payment refresh, repayment, and card-key export use the single-order endpoints `GET /orders/{id}`, `POST /orders/{id}/refresh`, `POST /orders/{id}/repay`, and `GET /orders/{id}/export`; the UUID is only an internal route locator and never grants access by itself. Replaying the same `idempotency_key` in the same guest session returns the same order; a different session or user is denied.

The delivery transaction locks the order, then locks each available card-key pool for every order line. It collects and verifies every requested quantity before marking any key SOLD, binding keys to the order, or changing the order to DELIVERED. Concurrent delivery attempts for one order are serialized by the order-row lock. See [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) for the PostgreSQL concurrency test.

## Payment channels

Each external payment creates an independent `PaymentAttempt` with immutable channel, provider, payment-type, and configuration snapshots. Callback signature verification, exact amount comparison, server-side payment-state verification, and webhook idempotency use that attempt snapshot; the `Order` stores no provider trade number or payment action. A client callback cannot mark an order paid by itself. Only a provider that explicitly declares its query API unavailable and permits signed callbacks may use that policy; network errors, empty or unpaid responses, amount mismatches, and invalid signatures remain failures. A repeated `trade_no` is handled through the unique webhook event. The provider extension contract is documented in [docs/PAYMENT_PROVIDER.md](docs/PAYMENT_PROVIDER.md).

An Epay-compatible channel stores only `api_url` (gateway), `pid` (merchant ID), and `key` (merchant secret). A root gateway URL returns a browser `Form POST` to `/submit.php`; an explicit `/submit.php` URL posts directly to that endpoint; an explicit `/mapi.php` or `/pay/apisubmit` URL uses a server-side form API POST. API `qrcode` and `qr_code` values are always raw QR payloads rendered locally by the frontend, including HTTP(S) values; they are never treated as pages or embedded in the QR area. Valid HTTP(S) values in `payurl`, `payurl2`, `url`, or `pay_action_url` become top-level redirects, while `urlscheme` becomes a deep link. If an explicitly configured API endpoint returns HTML or non-JSON, creation fails with guidance to configure the gateway root or `submit.php`. Server-side payment status checks remove the three endpoint suffixes and call `/api.php` on the gateway root. The server generates callback and payment-result return URLs from `PUBLIC_SITE_URL`; sensitive fields are masked in admin responses, and public APIs never return provider configuration or keys.

## Verification commands

```bash
# Web
pnpm install --frozen-lockfile
pnpm --filter @myshop/web exec tsc --noEmit
pnpm --filter @myshop/web lint
pnpm --filter @myshop/web build

# API unit/application tests
cd apps/api
mvn -B verify

# PostgreSQL delivery integration tests (requires local Docker)
mvn -B -Dtest=PostgresDeliveryIntegrationTest test

# Compose topology, project identity, and Caddy checks (requires Compose v2)
cd ../..
bash scripts/check-compose.sh
```

Maintainers manually dispatch GitHub Actions to run checks and build the images required by the change; production deployment follows the separate process above.

## Reference and license

The Orion Key MIT license is retained. Third-party sources, retained scope, and the ACG behavior-reference boundary are recorded in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
