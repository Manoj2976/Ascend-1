# Ascend Backend

Spring Boot 3 + PostgreSQL API for the Ascend task manager: targets, tasks, journal, placement tracker,
and the **repeating reminders** (first notification at the task's time, then every N minutes until it is ticked
or the window ends).

> **Status:** written to match the React frontend's data model, but it was **not compiled or tested in the
> environment it was written in** (Maven Central was blocked there). Run `mvn test` first. The tests cover
> the reminder rule, recurrence, auth, ownership, and the localStorage import. If something fails, fix that
> before deploying.

## Stack

Java 21, Spring Boot 3.3, Spring Security (JWT), Spring Data JPA, PostgreSQL, Web Push (VAPID), Telegram Bot API.

## Run locally (STS / terminal)

1. Create a database: `createdb ascend` (or any Postgres you have).
2. Set the variables from `.env.example` (STS: *Run Configurations → Environment*). At minimum `DATABASE_URL`,
   `DB_USERNAME`, `DB_PASSWORD`, `JWT_SECRET`. Secrets are read from the environment only —
   `application.properties` intentionally contains no secret values.
3. `mvn spring-boot:run`, or run `AscendApplication` from STS. Tables are created automatically on first start.
4. Open `requests.http` in VS Code (REST Client extension) and try Register → Login → create a task.

```bash
mvn test                       # unit + integration tests (in-memory H2, no Postgres needed)
mvn package -DskipTests        # builds target/ascend-backend.jar
```

## How the reminders work

`ReminderScheduler` wakes every 15 seconds (`REMINDER_TICK_MS`), but ticks are local time checks against an
in-memory snapshot of settings, task candidates and the timetable. The database is read only on a refresh
(`REMINDER_REFRESH_MS`, default 10 minutes, or immediately after a state/settings/task write) and when a
reminder is actually due — so an always-awake backend does not burn a free database's SQL-operation
allowance on idle polling. For each user, `ReminderProcessor` looks at
today's tasks **in the user's time zone** (default `Asia/Kolkata`, change it in settings):

- a task is *ringing* from its time until time + `windowMin` (default 30);
- while ringing and not ticked, send immediately, then again every `intervalMin` (default 5);
- ticking the task (from the app **or the Telegram button**) stops it at once;
- the count of reminders sent is stored in `reminder_logs`, so a restart doesn't re-send or lose track.

Each reminder goes to every channel you have set up:

| Channel | Works when the app is closed? | Setup |
| --- | --- | --- |
| Browser push (Web Push) | Yes (iPhone: only after *Add to Home Screen*, iOS 16.4+) | VAPID keys + subscribe from the frontend |
| Telegram | Yes, and it has a **✅ Done** button that ticks the task | Create a bot, set 3 env vars, link from the app |

### VAPID keys (once)

```bash
npx web-push generate-vapid-keys
```
Put them in `VAPID_PUBLIC_KEY` / `VAPID_PRIVATE_KEY`. `GET /api/push/config` then returns the public key.

### Telegram (optional, recommended as a backup)

1. In Telegram, talk to **@BotFather** → `/newbot` → copy the token and the bot's username.
2. Set `TELEGRAM_BOT_TOKEN`, `TELEGRAM_BOT_USERNAME`, `TELEGRAM_WEBHOOK_SECRET` (a long random string of letters and digits only, since it becomes part of a URL) and
   `PUBLIC_URL` (your deployed backend URL). On startup the backend registers its webhook with Telegram.
3. In the web app: **Settings → Telegram reminders → Connect**, tap *Open Telegram*, press *Start*. (API: `POST /api/telegram/link-code`.)

   Telegram can only call a **public https** address, so the webhook cannot work on `localhost`. Test linking on your deployed Render backend, or locally through a tunnel such as ngrok (set `PUBLIC_URL` to the tunnel address).
4. `POST /api/notifications/test` sends a test message to every channel.

   Once linked, Telegram also sends a **class heads-up** before each timetable
   Class/Lab entry (subject, time and place), 30 minutes ahead by default.
   Change the lead time or turn it off in **Settings → Telegram reminders →
   Class reminders** (`classRemindersEnabled` / `classReminderLeadMin` in
   settings, 1-180 minutes). Times use the account time zone
   (`Asia/Kolkata` by default); each class occurrence is announced once.

## Deploy on Render

1. Push this folder to GitHub (its own repo, or a `backend/` folder).
2. Render → New → Web Service → Docker (or New → Blueprint and use `render.yaml`).
3. Set the environment variables from `.env.example`. `CORS_ORIGINS` must be your Vercel URL, and `PUBLIC_URL`
   your Render URL.

**Database:** do *not* use Render's free PostgreSQL. It expires 30 days after creation (14-day grace, then it is deleted)
[per Render's docs](https://render.com/docs/free), which would wipe your journal. Use a free Postgres from another provider
(for example Neon or Supabase; check their current limits) and paste its connection string into `DATABASE_URL`.
Both `jdbc:postgresql://…` and `postgres://user:pass@host/db` forms work.

**Keep it awake:** Render's free web service spins down after 15 minutes without traffic, and the scheduler sleeps with it.
Create a free monitor on UptimeRobot or cron-job.org that requests `GET https://<your-service>/api/health` every 5-10 minutes.
Telegram button taps also wake it.

**After you create your account** set `ALLOW_REGISTRATION=false`, so nobody else can sign up on your public API.

Run **one instance** only; with two, every reminder is sent twice.

## API

Everything except `/api/auth/*`, `/api/health` and the Telegram webhook needs `Authorization: Bearer <token>`.
JSON shapes match what the React app keeps in localStorage (empty string = none, `repeat` is lower-case, dates are `yyyy-MM-dd`).

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/api/auth/register` | `{email, password, name?}` → `201 {verificationRequired: true, email, message}` (no token; see Email verification) |
| POST | `/api/auth/login` | Step 1 `{email, password}` → `{token, email, name, otpRequired: false}`; with `LOGIN_OTP_ENABLED=true` a correct password instead returns `{otpRequired: true, email, message}` with **no token** and emails a sign-in code. Unverified accounts get `403 {code: "EMAIL_NOT_VERIFIED", message, email}` |
| POST | `/api/auth/login/verify-otp` | Step 2 `{email, code}` → `{token, email, name}` (JWT issued only now); wrong/expired/used codes get `400 {code: "INVALID_OR_EXPIRED_TOKEN", message}` |
| POST | `/api/auth/login/resend-otp` | `{email, password}` (password re-checked, generic `401` on failure) → `200 {message}`; cooldown/hourly cap keep the previous code valid |
| POST | `/api/auth/verify-email` | `{email, code}` (OTP; the emailed link's `{token}` also works) → `{message}`; wrong/expired/used codes get `400 {code: "INVALID_OR_EXPIRED_TOKEN", message}` |
| POST | `/api/auth/resend-verification` | `{email}` → always `200 {message}` (generic, whether or not the account exists) |
| GET / POST | `/api/tasks` | list / create `{title, date, time?, category?, repeat?, goalId?, notes?}` |
| PUT / DELETE | `/api/tasks/{id}` | edit / delete |
| POST | `/api/tasks/{id}/toggle` | tick or untick one day: `{date?}` (default today). Moves a linked monthly target by ±1 |
| GET / POST | `/api/goals` | `{type: FINAL\|MONTHLY\|DAILY, title, target, progress?, unit?, month?, deadline?, parentId?}` |
| PUT / DELETE | `/api/goals/{id}` | edit / delete (linked tasks and child targets are kept, just unlinked) |
| POST | `/api/goals/{id}/log` | daily targets: `{date?, delta}` |
| GET | `/api/journal` | all entries keyed by date |
| GET / PUT / DELETE | `/api/journal/{date}` | `{mood?, text?, learned?, plan?}`; only the fields you send are changed |
| GET / POST | `/api/applications`, PUT / DELETE `/api/applications/{id}` | placement tracker; status is one of Wishlist, Applied, Online Test, Interview, Offer, Rejected |
| GET / POST | `/api/focus` | minutes per day / add a finished session `{minutes, date?}` |
| GET / PUT | `/api/settings` | name, theme, windowMin, intervalMin, sound, notifications, streakThreshold, timezone |
| GET / PUT | `/api/state` | the whole account in one object, including `timetable` and `diet` (stored as JSON) and a `revision`. This is what the frontend syncs through |
| GET | `/api/push/config` | `{enabled, publicKey}` |
| POST / DELETE | `/api/push/subscribe` | save / remove a browser's `PushSubscription` (send `JSON.stringify(subscription)`) |
| POST | `/api/notifications/test` | send a test through every channel |
| POST / DELETE | `/api/telegram/link-code`, `/api/telegram/link` | link / unlink Telegram |
| GET | `/api/health` | liveness check for the uptime pinger |

Errors are `{ "error": "…" }` (validation errors add `"fields": { "title": "…" }`), except the
email-verification errors above, which are `{ "code": "…", "message": "…" }`.

## Email OTP: signup verification + two-step sign-in

New accounts must verify their email before they can sign in. Registering emails a **6-digit OTP
code** (plus an optional verification link `<APP_FRONTEND_URL>/verify-email?token=…` in the same
email); the frontend asks for the code and POSTs `{email, code}` to `/api/auth/verify-email`, then
sends the user to sign in. Codes expire after `EMAIL_VERIFICATION_EXPIRY_MINUTES` (default 10),
allow `EMAIL_VERIFICATION_MAX_ATTEMPTS` wrong guesses (default 5) before they are invalidated, work
once, and requesting a new code (`/api/auth/resend-verification`, 60s cooldown, max 5/hour by
default) invalidates older ones. Only hashes are stored (SHA-256 of `email + ":" + code`, and of the
link token); codes are never logged.

Accounts created **before** this feature have no verification flag and are treated as verified, so
nobody existing is locked out of signup verification.

**Login OTP** (`LOGIN_OTP_ENABLED`, default `false`): when enabled, **every** sign-in is two steps.
`POST /api/auth/login` checks the password first (wrong password = the same generic `401` as always,
no code emailed); on success it emails a fresh 6-digit sign-in code and returns
`{otpRequired: true, email, message}` with no JWT. Only `POST /api/auth/login/verify-otp` with the
correct code returns `{token, email, name}`. Sign-in codes use the same protections as verification
codes (hashed at rest with a purpose-separated hash, 10-minute expiry, 5 attempts, single-use, new
code invalidates the old, 60s resend cooldown, max 5/hour) but no link is emailed, and a signup code
can never be used as a sign-in code or vice versa. An unverified account still gets
`403 EMAIL_NOT_VERIFIED` at step 1 and must verify its signup code first; its next sign-in then also
needs a login code. Resending a sign-in code re-checks the password, so codes cannot be spammed to
an account whose password the requester does not know.

Safe rollout: keep `LOGIN_OTP_ENABLED=false` until the SMTP variables below are set on Render **and**
a test code has actually been received, then flip it to `true` and redeploy. If it is enabled while
SMTP is not fully configured, sign-in fails closed with `503 {code: "LOGIN_OTP_UNAVAILABLE"}` rather
than silently dropping the second factor; the escape hatch is `LOGIN_OTP_ENABLED=false` + redeploy.
Note existing JWTs (24-hour expiry) keep working when the flag is flipped — the OTP applies at the
next password sign-in, not to already signed-in sessions.

Mail is sent from **iCloud Mail** (`manojkumarbattula@icloud.com`). Set these on Render (dashboard →
Environment; existing services do not pick up new `render.yaml` values automatically):

```
SMTP_HOST=smtp.mail.me.com
SMTP_PORT=587
SMTP_AUTH=true
SMTP_STARTTLS=true
SMTP_USERNAME=manojkumarbattula@icloud.com
MAIL_FROM=manojkumarbattula@icloud.com
SMTP_PASSWORD=<Apple app-specific password>
APP_FRONTEND_URL=https://your-app.vercel.app
```

`SMTP_PASSWORD` must be an **Apple app-specific password** (appleid.apple.com → Sign-In and
Security → App-Specific Passwords; requires two-factor authentication on the Apple ID), not the
Apple ID password. It lives only in Render's environment — never in code or git. Sender and
credentials stay configurable through these variables if the address ever changes. If `SMTP_HOST`
is unset, no mail is sent but registration still succeeds — the user can resend once SMTP is
configured, so configure SMTP **before** opening registration.

**Render Free blocks outbound SMTP ports (25/465/587)**, so direct iCloud SMTP
from Render times out. Use the signed HTTPS relay instead: Ascend-2's
`api/mail-relay.js` Vercel Function sends via iCloud SMTP from Vercel (where
587 is allowed). Set the SMTP variables above **on Vercel** (plus
`MAIL_RELAY_SECRET`), and on Render set:

```
MAIL_RELAY_URL=https://ascend-2-ten.vercel.app/api/mail-relay
MAIL_RELAY_SECRET=<same long random secret as Vercel>
LOGIN_OTP_ENABLED=false
```

Requests are HMAC-SHA256 signed with the shared secret; when the relay is
configured it is used instead of direct SMTP (direct SMTP remains the
fallback for hosts that allow it, e.g. Oracle). Generate the secret yourself
(e.g. a password manager's generator, 32+ characters) and paste it into both
dashboards — never commit it or send it in chat. Keep `LOGIN_OTP_ENABLED=false`
until a real test code arrives through the relay, then flip it to `true`.

## Moving your data from the browser to the database

In the web app: **Settings → Export**, then:

```bash
curl -X PUT https://<backend>/api/state \
  -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  --data-binary @ascend-backup-2026-11-10.json
```
Ids from the browser (`"g1"`) are re-mapped to real UUIDs and the links between tasks and targets are kept.

## How the frontend syncs

The React app keeps a working copy in localStorage and syncs the whole account through `/api/state`:

- `GET /api/state` returns everything plus `revision` (0 for a brand-new account).
- `PUT /api/state` replaces everything. Send the `revision` your copy was based on. If it is not the server's current revision the answer is **409**, so an old device can never overwrite newer data. Leave `revision` out to overwrite unconditionally.
- Ids that are UUIDs are kept (so reminder history survives a sync). An id that already belongs to another account is replaced with a new one. Non-UUID ids are re-mapped.
- `timetable` and `diet` are stored as JSON in the `user_data` table (limits: 500 KB and 2 MB).

Because tasks are saved on the server, the backend's reminder scheduler (Web Push and Telegram) works from them.

Other things to do when wiring the rest:

- Turn on push: fetch `/api/push/config`, then

```js
const reg = await navigator.serviceWorker.ready;
const sub = await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: urlBase64ToUint8Array(publicKey) });
await api("/api/push/subscribe", { method: "POST", body: JSON.stringify(sub) });
```
  `public/sw.js` in the frontend already handles the `push` event.
- Once push or Telegram is on, disable the frontend's in-browser `ReminderEngine`, otherwise you get each reminder twice.

## Project layout

```
config/    properties, DataSource (accepts postgres:// URLs), security + CORS
security/  JWT issue/verify and the request filter
domain/    JPA entities       repo/  Spring Data repositories
dto/       request/response shapes (match the React app)
service/   business rules (tick = move linked target, ownership checks, import/export)
reminder/  recurrence rules, the reminder rule, the scheduler
notify/    Web Push, Telegram client + webhook, link codes, fan-out
web/       REST controllers and error handling
```

## Known limits

- Tables are managed by `ddl-auto=update`. Move to Flyway migrations once the schema settles.
- No password-guessing rate limiting on login step 1 (OTP codes themselves are attempt- and
  rate-limited). Keep `ALLOW_REGISTRATION=false`, use a strong password, and enable
  `LOGIN_OTP_ENABLED` once SMTP is proven.
- Single-instance scheduler (no distributed lock).
- A task whose reminder window crosses midnight (e.g. 23:50 + 30 min) stops at midnight.
