# Twitter (X) home timeline: hybrid fan-out

[![tests](https://github.com/KVLMadhav/twitterSD/actions/workflows/test.yml/badge.svg)](https://github.com/KVLMadhav/twitterSD/actions/workflows/test.yml)

A small Twitter backend in plain **Java 17** and **PostgreSQL**, built to study one design problem: how to keep timelines fast without letting one celebrity tweet trigger millions of writes.

| Author | What happens on post | What happens on read |
|---|---|---|
| Below the follower threshold | **PUSH:** the tweet is copied into every follower's timeline rows, in one transaction | Read your own precomputed rows |
| At or above the threshold | **PULL:** the tweet is stored once, nothing is copied to followers | Fetched from followed accounts and merged by tweet id |

The choice is stored on each tweet (`tweets.delivery`), so a tweet never shows twice and never disappears when the author's follower count changes.

## Run it

Needs Docker with Compose v2, plus `bash` and `curl` for the demo (Git Bash or WSL on Windows).

```bash
docker compose down -v          # clean demo database; deletes this project's old data
docker compose up --build -d
curl localhost:8080/health      # {"status":"ok"}
bash scripts/demo.sh
docker compose down
```

The demo sets the celebrity threshold to 3 followers (`CELEBRITY_THRESHOLD` in `compose.yaml`). Look at `timelineRowsWritten` in the post responses: 3 for ada's pushed tweet, 1 for her celebrity tweet.

## Test it

```bash
docker compose down -v && docker compose up --build -d
bash scripts/verify.sh          # 31 end-to-end checks, including two race tests
```

GitHub Actions runs the same script on every push, plus a database-down check.

## API

| Method and path | Purpose |
|---|---|
| `POST /users` | Create a user |
| `GET /users/{id}` | Profile, follower count, celebrity flag |
| `PUT` / `DELETE /users/{id}/following/{otherId}` | Follow / unfollow (safe to repeat) |
| `POST /users/{id}/tweets` | Post a tweet; optional `Idempotency-Key` header makes retries safe |
| `GET /users/{id}/timeline?limit=&before=` | Home timeline, newest first, cursor paging |
| `GET /health` | App and database check |

## Where to look

- [`DeliveryPolicy.java`](src/main/java/learning/twitter/DeliveryPolicy.java): the PUSH or PULL rule
- [`TwitterService.java`](src/main/java/learning/twitter/TwitterService.java): business rules and transactions
- [`TwitterRepository.java`](src/main/java/learning/twitter/TwitterRepository.java): all SQL, including the fan-out and the merged timeline query
- [`db/schema.sql`](db/schema.sql): four tables, constraints and indexes
- [`GUIDE.md`](GUIDE.md): full system design guide with capacity estimates, trade-offs, scaling plan and interview questions
- [`VERIFICATION.md`](VERIFICATION.md): what has been tested and what has not

## Limits

This is a learning project, not a production service. It has no login, no backfill when you follow someone, no trimming of old timeline rows, and no load test. See `VERIFICATION.md` for what has and has not been tested.
