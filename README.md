# RecurringFlex Systems · PS009

A Java 21 subscription backend with five independently runnable Spring Boot applications. The API Gateway serves both public OpenAPI specifications in one Swagger UI. Subscription Service resolves Mock Payment Service through Eureka.

| Application | Local port | Responsibility |
| --- | --- | --- |
| Discovery Server | 8761 | Eureka server and registration dashboard |
| API Gateway | 8080 | Public API routing and Swagger UI |
| User Service | 8081 | Registration, authentication, and profiles |
| Subscription Service | 8082 | Plans, paid access, billing preferences, and lifecycle |
| Mock Payment Service | 8083 | Internal, durable mock payment authorizations |

Each business service owns a separate PostgreSQL database and login role. The services bind to loopback for local use. The reactor also contains a shared library for API errors, JWT handling, and OpenAPI configuration.

## Start, test, and stop

Use PowerShell in this directory with a JDK 21 or later and an installed PostgreSQL server distribution. Point `JAVA_HOME` to the JDK if an older version is configured. The Maven Wrapper downloads Maven on the first run.

```powershell
.\scripts\postgres.ps1
.\mvnw.cmd -B -ntp verify
.\scripts\start.ps1 -SkipBuild
.\scripts\verify.ps1
.\scripts\stop.ps1
.\scripts\postgres.ps1 -Stop
```

Run `.\scripts\start.ps1` without `-SkipBuild` to build, test, and start in one command. The script waits for service health and the gateway's OpenAPI routes. Logs are under `.runtime/logs`. The stop script uses recorded process IDs and start times. Stopping the services preserves PostgreSQL data under `.runtime/postgresql`.

To run any application individually after building, launch its jar from the project root. For example, `java -jar user-service/target/user-service-1.0.0.jar` starts User Service. Start Eureka first for discovery and set the environment variables required by that service before launching the jar. On systems with a POSIX shell, use `sh ./mvnw -B -ntp verify` to build.

- [Swagger UI](http://127.0.0.1:8080/swagger-ui.html)
- [Users OpenAPI](http://127.0.0.1:8080/openapi/users)
- [Subscriptions OpenAPI](http://127.0.0.1:8080/openapi/subscriptions)
- [Eureka dashboard](http://127.0.0.1:8761/)

## Browser dashboard

Start the backend with the commands above, then run `npm.cmd run dev` from the repository root with Node.js 22 or later. Open the [RecurringFlex dashboard](http://127.0.0.1:5173/recurringflex). It shows a labeled preview before sign-in. Register or sign in to use the live subscription and billing views. Administrators can create, edit, and retire plans from the Plans view.

The local dashboard server forwards the dashboard's public API requests to the gateway at `http://127.0.0.1:8080` by default. Set `RECURRINGFLEX_GATEWAY_URL` before starting the dashboard server if the gateway runs at a different origin.

## Local configuration

The PowerShell start script generates the required credentials in the git-ignored `.env.local` on first run. Open that file locally to get the administrator credentials. When launching jars directly, provide credentials and other settings as environment variables. The start script loads project-local database credentials from `.runtime/postgres.env` and applies `.env.local` settings last.

| Variable | Required by | Value or default |
| --- | --- | --- |
| `RF_JWT_SECRET` | User and Subscription | Base64-encoded secret of at least 32 random bytes, shared by both |
| `RF_PAYMENT_SECRET` | Subscription and Mock Payment | Shared internal credential of at least 32 characters |
| `RF_ADMIN_EMAIL` | User | Administrator email, seeded as `admin@recurringflex.test` by the script |
| `RF_ADMIN_PASSWORD` | User | At least 12 characters and at most 72 UTF-8 bytes |
| `RF_EUREKA_URL` | Optional for discovery clients | `http://127.0.0.1:8761/eureka/` |
| `RF_SCHEDULER_DELAY_MS` | Optional for Subscription | `1000` |
| `RF_DEMO_PLAN` | Optional for Subscription | `true` in the generated local config, `false` for direct jar launches by default |

### Hosted Supabase

When a completed cutover has created `.runtime/supabase.env`, the backend startup script uses Supabase by default. Run `.\scripts\start.ps1 -SkipBuild` to start the existing build. The Java services use three private schemas and separate database logins over the Supabase session pooler with TLS verification. The dashboard connects through the API gateway.

The local PostgreSQL files are retained as a backup. To start the stack against that database for a local recovery, start the project cluster with `.\scripts\postgres.ps1` and pass `-LocalPostgres` to `.\scripts\start.ps1`.

### PostgreSQL connection settings

The local PostgreSQL script uses the installed binaries and starts a project-only cluster on `127.0.0.1:5433`. It stores generated database passwords in the ignored `.runtime/postgres.env` file and binds the cluster to loopback. Use `RF_PG_BIN` or `-BinDirectory` to select a PostgreSQL installation directory.

To use an existing PostgreSQL server, create the three databases and give each service a login that owns its database. Set the JDBC URL, username, and password for each service in `.env.local` or provide them directly to its JVM. The services initialize their own schemas at startup.

| Service | Default database and role | Connection settings |
| --- | --- | --- |
| User | `recurringflex_users` | `RF_USER_DB_URL`, `RF_USER_DB_USER`, `RF_USER_DB_PASSWORD` |
| Subscription | `recurringflex_subscriptions` | `RF_SUBSCRIPTION_DB_URL`, `RF_SUBSCRIPTION_DB_USER`, `RF_SUBSCRIPTION_DB_PASSWORD` |
| Mock Payment | `recurringflex_payments` | `RF_PAYMENT_DB_URL`, `RF_PAYMENT_DB_USER`, `RF_PAYMENT_DB_PASSWORD` |

Default JDBC URLs use `jdbc:postgresql://127.0.0.1:5432/<database>`. The project-local script supplies URLs for port 5433. Accounts, plan IDs, subscriptions, and payment references can be carried over from H2. PostgreSQL stores billing timestamps at microsecond precision. The original H2 files under `.runtime/data` can be retained as a backup.

The User Service provisions the configured administrator on startup and updates that account if its configured password changes. Keep the same administrator email across restarts. Registration assigns `USER`. Passwords are hashed with BCrypt. JWTs expire after one hour and carry the account ID and role.

## Swagger walkthrough

In Swagger UI, select **Users** or **Subscriptions** from the definition dropdown. Expand the operation, click **Try it out**, fill the request, and click **Execute**. For protected operations, click **Authorize** and paste the raw `accessToken` value. When switching roles, use **Logout** in the authorization dialog before adding the other token. Check authorization after switching definitions.

1. Select **Users**. Run `POST /api/auth/register` and expect `201` with `role: USER`. Repeat with a second email and display name.

   ```json
   {"email":"sam@example.test","displayName":"Sam","password":"LocalDemoPass-123"}
   ```

2. Run `POST /api/auth/login` for both users and the configured administrator. Each successful response is `200` with a bearer token. Optionally authorize as the first user and run `GET /api/users/me` for a `200` profile.

   ```json
   {"email":"sam@example.test","password":"LocalDemoPass-123"}
   ```

3. Select **Subscriptions** and authorize as the administrator. Run `POST /api/plans`; expect `201` and copy the plan `id`. Use `PUT /api/plans/{id}` with the same body shape to edit it, and `DELETE /api/plans/{id}` to retire it once the walkthrough is done. Both operations return `200`.

   ```json
   {"name":"Walkthrough Monthly","description":"Sample plan","amount":9.99,"currency":"USD","billingIntervalSeconds":2592000}
   ```

4. Authorize as the first user. `GET /api/plans` returns available plans. Run `POST /api/subscriptions` with the plan ID and expect `201`. Copy the subscription `id` and `currentPeriodEnd`. Use `GET /api/subscriptions` or `GET /api/subscriptions/{id}` to verify `ACTIVE` and `accessActive: true`.

   ```json
   {"planId":"<plan UUID>","autoRenew":false,"paymentMethod":"MOCK_APPROVE"}
   ```

5. Authorize as the second user and run `GET /api/subscriptions/{id}` using the first user's subscription ID. Expect `404`. Authorize as the first user again.
6. Run `POST /api/subscriptions/{id}/renew` using the exact current period end from the latest response. Expect `200` with the end extended by one billing interval. Replaying the old date after success returns `409`.

   ```json
   {"expectedPeriodEnd":"<currentPeriodEnd from the latest response>"}
   ```

7. Run `PUT /api/subscriptions/{id}/billing` to select the declining method. Run the renewal again using the new current period end. Expect `402`. Read the subscription and confirm the paid period end is identical, the status is `ACTIVE`, and access remains active.

   ```json
   {"autoRenew":false,"paymentMethod":"MOCK_DECLINE"}
   ```

8. Run `POST /api/subscriptions/{id}/cancel` with the same ID. Expect `200`, `CANCELLED`, `autoRenew: false`, and continued access until the returned `currentPeriodEnd`.

### Scheduled renewal and expiry

The local start script enables the seeded **Quick Lifecycle Demo** plan, ID `00000000-0000-4000-8000-000000000009`. It bills USD 1.00 every 15 seconds. For a repeat walkthrough with a reused database, use fresh demo accounts.

1. As one user, activate the demo plan with `autoRenew: true` and `MOCK_APPROVE`. Record the initial `currentPeriodEnd`.
2. As another user, activate the same demo plan with `autoRenew: false` and `MOCK_APPROVE`. Record that subscription's end as well.
3. About 17 seconds after each activation, fetch the corresponding subscription. An automatically renewed subscription has `ACTIVE` status and a later period end. An opted-out subscription has `EXPIRED` status, its original period end, and `accessActive: false`.
4. To see an automatic decline, use a fresh demo enrollment, activate with `MOCK_APPROVE`, then set `autoRenew: true` and `MOCK_DECLINE` before the first interval ends. It expires at its original end.

## Lifecycle and API behavior

- **Plans.** Billing intervals are fixed numbers of seconds, from 5 seconds to 365 days. Each account can have one subscription per plan. Billing terms are captured on the first activation attempt. Plan edits apply to new enrollments. Retirement hides the plan and closes it to new activations. Existing subscriptions can renew on their saved terms.
- **Paid periods.** An approval is required to create or extend paid access. Early renewal adds one interval to the current paid window and preserves its start. Renewal after expiry starts a fresh window. A declined payment leaves the paid dates unchanged.
- **Cancellation.** Cancellation records `CANCELLED` immediately and disables future renewal. The existing paid window remains valid up to, but excluding, `currentPeriodEnd`. Repeating cancellation preserves the original cancellation date. Cancelled subscriptions are terminal.
- **Automatic billing.** The scheduler checks subscriptions each second by default and starts eligible renewals up to two seconds before the paid period ends. An approval during the paid period extends it without a gap. A decline preserves access through the original paid period and uses the one automatic attempt for that period. An opted-out or declined subscription becomes `EXPIRED` at its paid boundary and can be renewed manually.
- **Retries and concurrency.** The scheduler recovers persisted pending attempts after a payment timeout or restart. Subscription Service records a billing attempt, calls Mock Payment Service outside the database transaction, and applies its outcome in a separate transaction. Payment uses a unique subscription ID and billing cycle, so a replay returns the original approval. Renewal uses `expectedPeriodEnd` to keep repeated requests from extending the same window twice. Billing preference changes and cancellation return `409` while a payment outcome is pending.
- **HTTP errors.** `400` covers invalid input, `401` covers missing or invalid credentials, `402` means a declined mock payment, `403` means insufficient permissions, `404` covers unknown or unowned resources, `409` covers conflicts, and `503` indicates that the payment outcome is pending. Error responses use `application/problem+json`.

## Verification

The Maven build runs the isolated subscription and payment tests. They cover ownership, activation, manual and scheduled renewal, expiry, cancellation, a lost payment response, and concurrent billing.

With the stack running, execute `.\scripts\verify.ps1` from the RecurringFlex directory. It checks all four Eureka registrations, the gateway's Swagger definitions, JWT authentication and role restrictions, and the full lifecycle through the gateway. It creates four disposable user accounts and retires its test plan after the run. The local databases store the verification accounts and billing records.
"# SOA-Final-Review" 
