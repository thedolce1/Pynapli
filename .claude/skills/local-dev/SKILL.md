---
name: local-dev
description: Run Pynapli locally — infra, server, seed data, dev login, web/desktop dev shells. Use when running or smoke-testing the app locally.
---

# Local dev environment

Docker infra, server start, seed script, dev login and health checks: `README.md` ("Local Prerequisites" onward). Dev login: `dev@pynapli.local` / `PynapliDevPass123!` (after `.\scripts\seed-dev-data.ps1`; add `-SetAndroidEmulatorLocation` to set emulator GPS). Seeding, load tests and QA scripts need the server started with `$env:PYNAPLI_DEV_SIGNUP_SHORTCUTS_ENABLED = 'true'` (dev sign-up routes, off by default, loopback only); restart without it before `scripts/start-demo-tunnel.ps1`. Dev Store purchases (the debug build's checkout, used by `scripts/android-store-qa.ps1`) are also off by default and loopback only: start the server with `$env:PYNAPLI_DEV_STORE_PURCHASES_ENABLED = 'true'` for Store QA; the tunnel script refuses while they are on.

Dev shells not in the README:

```powershell
.\gradlew.bat :webApp:wasmJsBrowserDevelopmentRun     # web PWA dev server on :8081 (API stays on :8080)
.\gradlew.bat :desktopApp:run                         # desktop shell — same Compose UI, no emulator (dev-only)
.\gradlew.bat :desktopApp:hotRunDesktopAsync          # hot reload (needs a JetBrains Runtime)
.\gradlew.bat :desktopApp:reload                      # push edits into the running hot shell, keeping state
.\scripts\compose-metrics.ps1                         # Compose stability report (opt-in; -Android for shipping variant)
```

Repeated dev logins trip the auth rate limit — `docker exec pynapli-redis redis-cli FLUSHDB` resets it (seeded data lives in Postgres).
