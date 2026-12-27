# Verification: what was actually run

**Environment for the checks run by hand:** JDK 21.0.13 compiling with `--release 17` (`javac -Xlint:all`, zero warnings); PostgreSQL 16 (local server, not a container); PostgreSQL JDBC 42.7.15 and Jackson 2.23.0 (the versions pinned in `pom.xml`).

## Run by GitHub Actions on every push
- Builds the Docker image (including the Maven build) and starts it with `postgres:17-alpine` through Docker Compose.
- Runs `scripts/verify.sh`: 31 end-to-end checks. The first run, on 27 December 2026, passed all 31.
- Stops PostgreSQL, expects 503, starts it again and expects the app to recover.
- Runs `scripts/demo.sh` on a fresh database.

## Run by hand and passed
- Compiled all eight source files.
- Applied `db/schema.sql` to an empty database.
- Ran `scripts/demo.sh` on fresh databases several times, including the final code: identical output each time (timestamps masked). Covers: users, follow, PUSH post, celebrity PULL post, merged timelines (Bob, Dave, author), cursor paging, safe retry (201, 200 replayed, 409), invalid input (281 chars, empty body, self-follow, unknown user, unknown JSON field), unfollow, Race A (8 parallel identical posts → one tweet), Race B (10 parallel follows → +10 exactly).
- Counter vs real: `users.follower_count` equals `count(*)` of `follows` for every user after the races.
- Threshold crossing and back (2 → 3 → 2 followers): tweets PUSH, PULL, PUSH, each shown once, in order.
- Cursor paging by 4 across both paths returned exactly the unpaged list, no duplicates.
- Database down: PostgreSQL stopped → `503 DATABASE_UNAVAILABLE`; restarted → `/health` 200 without restarting the app.
- Misc errors: 405 wrong method, 404 unknown route, 400 `INVALID_LIMIT`, 409 `HANDLE_TAKEN` (case-insensitive), 400 `INVALID_IDEMPOTENCY_KEY`.
- Repeated follow and unfollow return `changed:false` and leave the counter unchanged.
- `CHECK` constraints reject an all-space tweet body.
- `EXPLAIN (ANALYZE, BUFFERS)` of the real timeline query on a scratch database (1,000,000 PULL tweets, 1,000,000 PUSH tweets, about 1,020,000 timeline rows): 0.79 ms (friendly layout), 2.2 ms (unfriendly layout), 5.3 ms when following 50 celebrities.

## Not run
- The PowerShell commands in the guide.
- Any load or throughput test.
- A crash during fan-out.
- Docker Desktop on Windows or macOS, and the scripts on Git Bash.
