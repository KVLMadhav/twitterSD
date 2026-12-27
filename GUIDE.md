# Twitter (X) — System Design Learning Guide

**Stack of the working project:** Java 17, JDBC, PostgreSQL 17, Docker Compose. No Spring, no Redis, no Kafka, no frontend.
**Unique feature:** Celebrity-Aware Hybrid Fan-out (a tweet from a very popular account is *pulled* by readers instead of *pushed* to millions of timelines).

> **How to read this guide.** Parts 1–11 are design only. Do not skip them: in an interview, the design is 80% of your score. Part 12 has the code, Part 13 the commands. Everything marked **[FUTURE]** is *only discussed*. It is not in the project.
>
> **What was actually run.** I compiled and ran this exact code on JDK 21 (`--release 17`) against a real PostgreSQL 16 and executed the demo script, the race tests, a database-down test and `EXPLAIN ANALYZE` on a larger scratch dataset. The outputs in this guide are copied from those runs. GitHub Actions then builds the Docker image with Maven, starts it with PostgreSQL 17 and runs 31 end-to-end checks on every push. See `VERIFICATION.md` for the full list.

**Contents:** Part 1 Scope · Part 2 Unique feature · Part 3 Requirements · Part 4 Capacity · Part 5 High-level design · Part 6 API · Part 7 Database · Part 8 Low-level design and flows · Part 9 Deep dive · Part 10 Failures and trade-offs · Part 11 Scaling · Part 12 Code · Part 13 Run and verify · Part 14 Design-to-code map · Part 15 Interview Q&A · Final consistency check

---

# PART 1 — Understand the title and set the scope

## 1.1 What Twitter (X) is, in plain language

Twitter is a place where people post short messages (called **tweets**, up to 280 characters) and read the tweets of the people they **follow**. The page you see when you open the app is your **home timeline**: a list of recent tweets from the accounts you follow, newest first.

## 1.2 Who uses it

- **Writers** post tweets. Most have a few hundred followers.
- **Readers** open the timeline many times a day. Most users read much more than they write.
- **Celebrities** (athletes, politicians, brands) have millions of followers. There are few of them, but each tweet reaches a huge audience.

## 1.3 The main problem it solves

"Show me what the people I care about said recently, instantly, no matter how many people there are." The hard part is not storing a tweet. The hard part is **building each person's personal timeline fast, for hundreds of millions of people at once.**

## 1.4 One user, start to finish

1. Bob signs up (`POST /users`).
2. Bob follows Eve and Ada (`PUT /users/2/following/5`).
3. Eve posts "Hello from eve". Eve has only 1 follower, so the system **copies** the tweet into Bob's personal timeline right away.
4. Ada is a celebrity. When Ada posts, the system does **not** copy it to every follower. It saves the tweet once.
5. Bob opens his timeline (`GET /users/2/timeline`). The system reads his pre-built timeline (Eve's tweet) **and** fetches Ada's recent tweets on the spot, merges them by time and returns one list.
6. Bob taps "unfollow Ada". Her tweets vanish from his timeline.

## 1.5 The most important operations

| Operation | How often | Why it matters |
|---|---|---|
| Read home timeline | Very high (about 30× more than posting, see Part 4) | The product. Must be fast. |
| Post a tweet | High | Must never lose or duplicate a tweet. |
| Follow / unfollow | Medium | Changes whose tweets you see. Counters must stay correct. |

## 1.6 What makes it interesting for backend design

1. **Read-heavy.** Timeline reads far outnumber writes, so we do work at *write* time to make *reads* cheap. This is called **fan-out on write**.
2. **The celebrity problem.** Fan-out on write costs "one insert per follower". One tweet from an account with 5 million followers = 5 million inserts. That is the central design question of Twitter, and it is what our unique feature solves.
3. **Ordering and paging.** A timeline changes while you scroll it. Paging must not repeat or skip tweets.
4. **Counters and concurrency.** Thousands of people follow the same account at once. A follower counter must not lose updates.

## 1.7 Two scopes

### A. Interview-scale design (what you would *talk about*)

A large Twitter would have: load balancers, an API gateway with authentication and rate limits, tweet/timeline/graph/search/notification services, a sharded database, a cache for timelines, a message queue for asynchronous fan-out, object storage and a CDN for media, a search index, a trends pipeline, and many data centers.

**All of this is [FUTURE] unless Part 12 shows it in code.**

### B. The working learning project (what you can *run*)

| Included in the code | Not in the code (discussed only) |
|---|---|
| Java HTTP API (JDK `HttpServer`) | Authentication, rate limiting, API gateway |
| PostgreSQL: `users`, `follows`, `tweets`, `timeline_entries` | Sharding, replicas, any second database |
| **Hybrid fan-out** (the unique feature) | Redis/timeline cache, Kafka/queue-based fan-out |
| Safe retry of a post (`Idempotency-Key`) | Search, trends, notifications, retweets, likes, replies, media |
| Follow/unfollow with a correct counter | Backfill of old tweets when you follow someone |
| Cursor-paged home timeline | Trimming old timeline rows, deleting tweets |
| One Docker image for the app + one for PostgreSQL | Load balancer, multiple app servers |

## 1.8 Assumptions (stated, not hidden)

1. There is **no login.** The user id is in the URL. In real life, the id comes from an authenticated token.
2. A tweet is plain text, 1–280 characters. No media, replies, retweets or likes.
3. The timeline shows tweets from people you follow, plus your own, newest first. No ranking algorithm.
4. "Newest" means "highest tweet id". Ids are handed out by PostgreSQL in increasing order.
5. When you follow someone, you see their **future** tweets (and, for a celebrity, all their celebrity-era tweets). Old normal tweets are **not backfilled** into your timeline. This is a deliberate simplification (see Part 10).
6. Users and tweets are never deleted.
7. One PostgreSQL server, one app process.
8. The celebrity threshold is a setting. The demo uses **3 followers**; a real system would use hundreds of thousands or millions.

---

# PART 2 — Select ONE title-specific unique feature

## 2.1 Three candidates

| | **A. Celebrity-aware hybrid fan-out** | **B. Trending hashtags (sliding window)** | **C. Mute-aware timeline** |
|---|---|---|---|
| What it is | Normal authors' tweets are copied to followers' timelines at post time. Celebrities' tweets are fetched at read time. Both are merged. | Count hashtags per minute; show the top tags of the last 60 minutes. | Users can mute accounts; the timeline hides them. |
| **Fit for Twitter** | Excellent. This is *the* Twitter scaling problem. | Very good, but "trends" is an analytics side feature. | Good, but common to many products. |
| **Usefulness in a real product** | Makes timelines both fast and affordable. | High (discovery). | Medium (user control). |
| **Engineering concept** | Read/write trade-off, write amplification, consistency between two data paths. | Time-window aggregation, hot rows. | Read-time filtering. |
| **Difficulty with Java + PostgreSQL only** | Medium. It needs one clean rule and one careful query. | Medium. | Low, and it teaches little. |

## 2.2 Decision

**Selected: A — Celebrity-Aware Hybrid Fan-out.** It is the defining design problem of this title. If an interviewer says "design Twitter", this is the question behind the question.

**Rejected: B and C.** They are good features, but B is a side pipeline and C is a simple filter. I do **not** implement them.

> **One supporting rule you will see in the code:** *safe retry* of a post using an `Idempotency-Key` header. I treat this as part of the **core post flow** ("a database rule needed for correct behavior"), the same way a primary key is. It is **not** the selected feature, and the interview section about the unique feature is about fan-out only. If you want a strictly minimal project, you can delete it (about 25 lines in `TwitterService` plus one index); fan-out works without it.

## 2.3 The feature in detail

### 1. Name in simple language
**"Pull for celebrities, push for everyone else."**

### 2. The exact problem it solves
If every tweet is copied into every follower's timeline (**push**, also called *fan-out on write*), a celebrity tweet causes millions of writes at once. The database is overloaded, followers get the tweet late, and the author's own request is slow. If instead *nobody's* tweets are copied and every read collects tweets from everyone you follow (**pull**, *fan-out on read*), every timeline open becomes a heavy query over hundreds of accounts, and reads are the most frequent operation.

### 3. Before and after

| | Before (push only) | After (hybrid) |
|---|---|---|
| Ada has 5,000,000 followers and tweets | 5,000,001 inserts in one transaction | 1 insert for the tweet + 1 for Ada's own row |
| Bob opens his timeline | 1 cheap read | 1 cheap read + one tiny index lookup for each account he follows (only celebrity tweets are found) |
| Eve (200 followers) tweets | 201 inserts | 201 inserts (unchanged) |

### 4. Functional requirements and behavior
- **FF1.** When an author posts, the system reads their follower count and chooses `PUSH` if it is below the threshold, `PULL` otherwise.
- **FF2.** `PUSH`: the tweet is copied into every follower's timeline rows and the author's own row, in one transaction.
- **FF3.** `PULL`: only the author's own row is written.
- **FF4.** The choice is **stored** on the tweet (`tweets.delivery`).
- **FF5.** The home timeline merges (a) the user's own timeline rows and (b) the newest `PULL` tweets of every account the user follows, newest first, with no duplicates.
- **FF6.** The response of a post says which path was used and how many timeline rows it cost (`delivery`, `timelineRowsWritten`).
- **FF7.** Unfollowing removes that author's tweets from the timeline on both paths.

### 5. Important edge cases
| Edge case | Behavior |
|---|---|
| Author crosses the threshold (2 → 3 followers) | Older tweets stay `PUSH`; newer ones are `PULL`. Both appear correctly, once. |
| Author drops *below* the threshold (someone unfollows) | Existing `PULL` tweets stay `PULL` and are still pulled. New tweets are `PUSH` again. |
| You follow a celebrity after they posted | You see all their `PULL` tweets (they are fetched live). |
| You follow a normal user after they posted | You do **not** see their older tweets (no backfill). |
| Author views their own timeline | Sees own `PULL` tweets via their own row. |
| User follows 0 accounts | Pull half returns nothing; own row still works. |
| Unfollow | `PUSH` rows are deleted; `PULL` tweets stop matching because the follow row is gone. |

### 6. Data it needs
- `users.follower_count` (to decide fast)
- `tweets.delivery` (`PUSH`/`PULL`) and `tweets.fan_out_rows` (cost, for observability)
- `timeline_entries(user_id, tweet_id)` (the precomputed timeline)
- Partial index `tweets_pull_idx` (only `PULL` tweets), see Part 7

### 7. API operations
`POST /users/{id}/tweets` (decides and fans out), `GET /users/{id}/timeline` (merges both paths), `PUT/DELETE /users/{id}/following/{otherId}` (changes the counter and cleans the timeline), `GET /users/{id}` (shows `celebrity: true/false`).

### 8. How a request moves
`Api` → `TwitterService.postTweet` → `DeliveryPolicy.choose` → `TwitterRepository.insertTweet / fanOutToFollowers` → PostgreSQL → JSON reply. Full walk-through in Part 8.

### 9. What could fail or be wrong
- A tweet is saved but its copies are not (half delivered).
- A tweet appears twice in a timeline (once from each path).
- The follower counter drifts away from the real number.
- The same post is sent twice because of a network retry.
- A tweet disappears from timelines after the author's follower count changes.

### 10. How the design handles those
| Risk | Defence |
|---|---|
| Half delivered | Tweet + all copies are in **one transaction** |
| Appears twice | Each tweet has exactly **one** `delivery` value; each half of the read query only returns its own kind |
| Counter drift | Counter and `follows` row change in **one transaction**; increment is atomic (`count = count + 1`) |
| Double post | Unique index on `(author_id, idempotency_key)` |
| Tweet disappears when counts change | The choice is **stored per tweet**, never recomputed |

### 11. Main trade-offs and limitations
- Every timeline read does one small index lookup **per account you follow** (most find nothing). Reads of users who follow many celebrities also fetch and merge more rows. Measured in Part 7.4.
- The threshold is a blunt rule (a count, not actual activity).
- No backfill on follow. `timeline_entries` grows forever (no trimming).
- The `follower_count` row of a famous user is a hot row (many follows queue on it).

### 12. Skill you learn
How to turn a scaling problem into a **small, explicit rule**, store the decision so the system stays consistent, and prove correctness with constraints and transactions instead of hope.

### 13. How to describe it honestly on a resume and in an interview
> "Built a small Twitter backend in plain Java and PostgreSQL that demonstrates hybrid fan-out. Normal users' tweets are copied to followers' timeline rows in a single transaction. Tweets from accounts above a follower threshold are pulled and merged at read time. The delivery choice is stored per tweet so timelines never show duplicates. I tested concurrent duplicate posts and concurrent follows against a real PostgreSQL."

**Do not say:** "handles millions of users", "production Twitter", "used Redis/Kafka". It is a one-process demo; I did not benchmark throughput.

## 2.4 Feature traceability checklist (first fill)

I fill it again at the end (Part 14). Here it is as a plan.

| Requirement | Architecture | API | Database | Java files | Runnable demo | Interview |
|---|---|---|---|---|---|---|
| FF1–FF3 Choose PUSH/PULL and fan out | Service decides, repository fans out (Part 5) | `POST /users/{id}/tweets` | `tweets.delivery`, `timeline_entries`, `follows_followee_idx` | `DeliveryPolicy`, `TwitterService.postTweet`, `TwitterRepository.fanOutToFollowers` | Demo steps 2, 3, 5 | U1–U6 |
| FF4 Store the choice | Stored on the tweet | response field `delivery` | `tweets.delivery` CHECK | `TwitterRepository.insertTweet` | Step 5, `psql` query in 13.7 | U5, U8 |
| FF5 Merge two paths | Read path (Part 5) | `GET /users/{id}/timeline` | `tweets_pull_idx`, PK of `timeline_entries` | `TwitterRepository.readTimeline` | Steps 6–7 | U3, U4, Q37, Q38 |
| FF6 Visible cost | Response | `timelineRowsWritten` | `tweets.fan_out_rows` | `TwitterService.postTweet` | Steps 2, 3, 5 | U2 |
| FF7 Unfollow cleans both paths | Service | `DELETE …/following/…` | `follows` PK, delete from `timeline_entries` | `TwitterService.unfollow`, `TwitterRepository.deleteInboxEntriesFromAuthor` | Step 10 | U9 |
| Threshold crossing | Per-tweet decision | `GET /users/{id}` (`celebrity`) | — | `DeliveryPolicy.isCelebrity` | Steps 4, 12 | U7 |

---

# PART 3 — Requirements and design goals

## 3.1 Functional requirements (priority order)

| # | Requirement | In the project? |
|---|---|---|
| F1 | Post a tweet (1–280 characters) | Yes |
| F2 | Read my home timeline, newest first, with paging | Yes |
| F3 | **Hybrid fan-out: choose PUSH or PULL per tweet (the unique feature)** | Yes |
| F4 | Follow and unfollow (safe to repeat) | Yes |
| F5 | Safe retry: posting the same request twice creates one tweet | Yes |
| F6 | Create a user and read a profile (shows follower count and `celebrity`) | Yes (minimal) |
| — | Likes, retweets, replies, media, search, trends, notifications, DMs | No (discussed only) |

Why this order: F1 and F2 are the product. F3 is what makes F1 and F2 affordable at scale, so it ranks right after them. F4 feeds F3 (the counter decides the path). F5 and F6 support the others.

## 3.2 Non-functional requirements that actually matter here

| Requirement | Why it matters for Twitter | How we recognize that we meet it |
|---|---|---|
| **Correctness / integrity** | A lost, duplicated or half-delivered tweet is visible to users and cannot be explained away. | Tweet + copies commit together; the counter always equals `count(*)` of follows (checked in 13.7); 8 parallel identical posts → 1 tweet. |
| **Timeline read latency** | It is the most frequent operation. Slow = users leave. | One timeline query touches a bounded number of rows. On my scratch data (1M celebrity tweets, ~1M inbox rows) it executed in about 0.8 ms (5 ms when following 50 celebrities). Not a throughput benchmark. |
| **Bounded write cost** | An unbounded fan-out can take the whole database down. | `timelineRowsWritten` per tweet is at most `threshold + 1`. |
| **Concurrent usage** | Many people follow/post at once. | Race tests in the demo (Part 13) pass: no lost counter updates, no duplicate tweets. |
| **Reliability** | The database can be down; the app must answer clearly, not hang or lie. | Stopping PostgreSQL gives `503 DATABASE_UNAVAILABLE` and the app recovers when it returns. |
| **Security (basics)** | Public input reaches SQL. | Prepared statements only, size limits, strict JSON, ports bound to localhost. *No authentication in the demo* (stated assumption). |
| **Maintainability** | You must be able to read and explain the code. | 8 small Java files, SQL only in one class, one rule per class. |
| **Growth** | Users and tweets only grow. | Part 4 numbers; Part 11 staged plan. |

Not included on purpose: "99.999% availability", "multi-region", "exactly-once everywhere". A single-process demo cannot honestly claim them.

## 3.3 The two biggest design challenges

1. **For the title:** build a timeline in milliseconds for people who follow hundreds of accounts, when reads outnumber writes about 30 to 1, *without* making writes impossible for accounts with millions of followers.
2. **For the unique feature:** two delivery paths must act as **one** timeline. A tweet must appear **exactly once**, even when follower counts change, even when the same request is sent twice, even when users follow and unfollow at the same time.

---

# PART 4 — Capacity estimation

> **These are example numbers I chose for learning. They are not measurements of the real Twitter.** Change an assumption and the conclusion should be re-checked; that is the skill.

## 4.1 Assumptions

| Assumption | Value |
|---|---|
| Daily active users (DAU) | 300 million |
| Timeline opens per user per day | 10 |
| Tweets posted per day | 100 million (about 1 tweet per 3 active users) |
| Average followers per tweet author | 200 |
| Share of tweets from celebrity accounts | 2% |
| Average followers of a celebrity | 5 million |
| Average tweet row size (text + metadata) | 300 bytes |
| Timeline row (`user_id`, `tweet_id`) with index overhead | about 70 bytes |

## 4.2 Requests per second

- **Reads:** 300M × 10 = **3 billion timeline reads/day**. 3,000,000,000 ÷ 86,400 s ≈ **35,000 reads/s average**. A peak of about 3× the average ≈ **100,000 reads/s**.
  *Meaning:* the read path must be cheap and cacheable. Each read can only afford a handful of index lookups.
- **Writes:** 100,000,000 ÷ 86,400 ≈ **1,160 tweets/s average**, peak ≈ **3,500/s** (a big event can be much more).
  *Meaning:* tweet *creation* itself is small. Reads : writes ≈ 35,000 : 1,160 ≈ **30 : 1**. That ratio is why we precompute timelines.

## 4.3 The calculation that justifies the unique feature

**Push for everyone (no hybrid):**
- Normal tweets: 98M × 200 followers = 19.6 billion timeline rows/day, about **227,000 rows/s average**. Heavy, but this is the price of fast reads, and it can be sharded.
- Celebrity tweets: 2M × 5,000,000 followers = **10 trillion rows/day**, about **116 million rows/s**.

The celebrity line is **500 times bigger** than the whole rest of the system. No database absorbs that. Skipping the copy for celebrities removes almost all of the write load while only *adding* a few lookups on the read side.

**Pull cost for a reader:** the read does one small index lookup for **each account the user follows**, because the query does not know in advance which of them are celebrities. For 200 followed accounts that is 200 lookups, and only the celebrities' lookups return rows. (I measured this in Part 7.4: 305 followed accounts cost about 0.8 ms; 50 followed celebrities with 20,000 tweets each cost about 5 ms.) That is tiny compared to 10 trillion writes, but it is a real cost that grows with "accounts followed", and Part 11 shows the first fix.

## 4.4 Storage

- Tweets: 100M × 300 B = **30 GB/day**, about **11 TB/year**.
- Timeline rows (push only for non-celebrities): 19.6B × 70 B ≈ **1.4 TB/day**.
  *Meaning:* timeline rows would dominate storage. They are **rebuildable** (derived data), so a real system keeps only the newest N per user (for example a few hundred to about a thousand) and drops the rest. **[FUTURE]**: the project does not trim.

## 4.5 What these numbers change in the design

| Number | Decision it drives |
|---|---|
| 30 : 1 read:write | Precompute timelines (push) |
| 116M rows/s for celebrities | Do not push celebrity tweets (pull) |
| 35k–100k reads/s | Bounded query shape, indexes, later a cache |
| 1.4 TB/day of timeline rows | Trim old rows; treat them as derived data |
| 1,160 tweets/s | A single primary can still take tweet inserts at first; sharding is a later stage |

Calculations that change no decision (for example exact bytes per row) are intentionally brief.

---

# PART 5 — High-level system design

## 5.1 Architecture of the working project

```text
                 curl / your tests
                        │  HTTP + JSON (port 8080)
                        ▼
 ┌─────────────────────────────────────────────────────────────┐
 │  app container  (Java 17, one process)                      │
 │                                                             │
 │  Api ───────────► TwitterService ─────► TwitterRepository   │
 │  routes, JSON,    business rules,        all SQL            │
 │  HTTP status      transactions            │                 │
 │                        │                  │                 │
 │                        ▼                  │                 │
 │                  DeliveryPolicy           │                 │
 │                  (PUSH or PULL?)          │                 │
 │                                           ▼                 │
 │                                      Db (JDBC connections)  │
 └───────────────────────────────────────────┬─────────────────┘
                                             │ JDBC (port 5432 inside Docker)
                                             ▼
 ┌─────────────────────────────────────────────────────────────┐
 │  db container  PostgreSQL 17                                │
 │  users · follows · tweets · timeline_entries                │
 └─────────────────────────────────────────────────────────────┘
```

Everything in this picture exists in the code. Nothing else does.

### Components and who owns which rule

| Component | Job | Rules it owns |
|---|---|---|
| `Api` | Pick the route, read JSON, write JSON, map errors to HTTP codes | Body size limit, unknown JSON fields rejected, status codes |
| `TwitterService` | Business rules, transaction boundaries | Tweet length, self-follow ban, idempotent follow/unfollow, **when to fan out**, cursor/limit rules |
| `DeliveryPolicy` | **The unique feature's one rule** | "followers ≥ threshold → PULL, else PUSH" |
| `TwitterRepository` | All SQL | Nothing about business. It runs statements. |
| `Db` | Open connections, begin/commit/rollback | Where a transaction starts and ends |
| PostgreSQL | Store data and **guard it** | Primary/foreign keys, `CHECK`s, unique indexes, atomic updates |

**Why this structure:** each layer has one reason to change. If the celebrity rule changes, only `DeliveryPolicy` changes. If you move to a different database, only `TwitterRepository` and `Db` change. If you change the URL layout, only `Api` changes. Rules that must *never* be broken (no duplicate key, no negative counter) are repeated in the database as constraints, because the database is the last line of defence.

## 5.2 One normal request: Eve (1 follower) posts

1. `POST /users/5/tweets {"body":"Hello from eve"}` reaches `Api`.
2. `Api` reads JSON into a `TweetRequest` and calls `TwitterService.postTweet`.
3. The service opens **one transaction**, reads Eve's row (`follower_count = 1`).
4. `DeliveryPolicy.choose(1)` with threshold 3 → `PUSH`.
5. `insertTweet` stores the tweet with `delivery = 'PUSH'`.
6. `insertOwnEntry` adds Eve's own timeline row. `fanOutToFollowers` runs **one** `INSERT … SELECT` that adds a row for every follower (Bob). Total rows = 2.
7. The service saves that count in `tweets.fan_out_rows`, the transaction commits.
8. Reply: `201` with `"delivery":"PUSH","timelineRowsWritten":2`.

## 5.3 One request using the unique feature: Ada (3 followers = celebrity) posts

Steps 1–3 are the same. Then:

4. `DeliveryPolicy.choose(3)` → **`PULL`**.
5. `insertTweet` stores the tweet with `delivery = 'PULL'`.
6. Only `insertOwnEntry` runs. **No fan-out statement is executed.** Rows written = 1.
7. Reply: `201` with `"delivery":"PULL","timelineRowsWritten":1`.

And later, when Bob reads his timeline, one SQL statement combines:

- **INBOX half:** newest rows from Bob's own `timeline_entries` (Eve's tweet, Ada's older PUSH tweets).
- **PULLED half:** for each account Bob follows, the newest `PULL` tweets (Ada's celebrity tweets).
- Merged by tweet id, newest first, cut to one page.

```text
 POST (Ada, PULL)                           GET timeline (Bob)
 ────────────────                           ───────────────────
 tweets ◄── 1 row                           INBOX  ◄─ timeline_entries (Bob's rows)  ─┐
 timeline_entries ◄── 1 row (Ada herself)   PULLED ◄─ follows ⋈ tweets_pull_idx      ─┼─► merge, sort, LIMIT
 (no copy for the followers)                                                          ─┘
```

## 5.4 [FUTURE] The larger architecture you would draw in an interview

**None of this is in the project.**

```text
 Clients ─► CDN (media) ─► Load balancer ─► API gateway (auth, rate limits)
                                             │
              ┌──────────────┬───────────────┼───────────────┬───────────────┐
              ▼              ▼               ▼               ▼               ▼
        Tweet service   Timeline service  Social graph   Search/Trends   Notifications
              │              │               │               │               │
              ▼              ▼               ▼               ▼               ▼
        Tweet store     Timeline cache   Follow store    Search index    Push/e-mail
        (sharded DB)    (in-memory)      (sharded DB)    + stream jobs
              │              ▲
              └─► Message queue ─► Fan-out workers ─┘     (async fan-out, retries)
```

Why each box exists: the *queue + workers* make fan-out asynchronous so a post returns fast; the *timeline cache* serves the most common read from memory; the *graph store* answers "who follows whom" at huge scale; the *search index* and *trends jobs* are separate workloads that should not share a database with timelines. Each adds failure modes. Part 11 says when to add each.

---

# PART 6 — API design

Seven endpoints. Every one is used by the demo. All bodies are JSON. Errors always look like `{"error": "CODE", "message": "…"}`.

> **Idempotent** means: calling it twice has the same effect as calling it once. This matters because networks fail and clients retry. Without it, a retry can create a second tweet or add 2 to a counter.

## 6.1 `POST /users` — create a user
- **Purpose:** make a user so the demo has someone to follow and tweet.
- **Request:** `{"handle":"ada","displayName":"Ada"}`. The handle is 1–30 letters, digits or `_`; names are case-insensitive for uniqueness.
- **Success `201`:** `{"id":1,"handle":"ada","displayName":"Ada","followerCount":0,"celebrity":false,"celebrityThreshold":3}`
- **Errors:** `400 INVALID_HANDLE`, `400 INVALID_DISPLAY_NAME`, `409 HANDLE_TAKEN` (also for `ADA` when `ada` exists).
- **Idempotent?** No. The second call fails with `409`, which is safe: nothing is duplicated.

## 6.2 `GET /users/{id}` — profile
- **Purpose:** see `followerCount` and whether the user currently counts as a celebrity.
- **Success `200`:** same shape as above. **Errors:** `404 USER_NOT_FOUND`, `400 INVALID_ID`.
- **Idempotent:** yes (a read).

## 6.3 `PUT /users/{id}/following/{otherId}` — follow
- **Purpose:** `{id}` starts following `{otherId}`. `PUT` ("make this relationship exist") fits better than `POST` because repeating it should not change anything.
- **Success `200`:** `{"followerId":2,"followeeId":5,"following":true,"changed":true,"followeeFollowerCount":1}`
- **Second call:** same `200`, but `"changed":false` and the count is **not** increased.
- **Errors:** `400 SELF_FOLLOW`, `404 USER_NOT_FOUND`, `400 INVALID_ID`.
- **Rules:** inserting the follow row and incrementing the counter happen in **one transaction**, and the counter moves only if a new row was really inserted.
- **Idempotent:** **yes**, by the primary key `(follower_id, followee_id)` plus "increment only when inserted".

## 6.4 `DELETE /users/{id}/following/{otherId}` — unfollow
- **Success `200`:** `{"followerId":2,"followeeId":1,"following":false,"changed":true,"followeeFollowerCount":2}`; if you did not follow, `"changed":false`.
- **Rules:** deletes the follow row, decrements the counter, and removes that author's tweets from the former follower's `timeline_entries` (all in one transaction).
- **Idempotent:** **yes.**

## 6.5 `POST /users/{id}/tweets` — post a tweet (the unique feature runs here)
- **Request:** `{"body":"Hello"}`. Optional header `Idempotency-Key: eve-post-001` (1–64 characters from `A-Z a-z 0-9 . _ : -`).
- **Success `201` (new tweet):**
  ```json
  {"tweetId":3,"authorId":1,"body":"ada tweet 2 (celebrity, not copied to followers)",
   "delivery":"PULL","timelineRowsWritten":1,"replayed":false,"createdAt":"2026-12-14T12:07:38.318306Z"}
  ```
- **Success `200` (same key replayed):** the **original** tweet, with `"replayed":true`.
- **Errors:** `400 EMPTY_TWEET`, `400 TWEET_TOO_LONG` (more than 280 characters), `400 INVALID_JSON` (unknown field such as `bodyy`), `400 INVALID_IDEMPOTENCY_KEY`, `404 USER_NOT_FOUND`, `409 IDEMPOTENCY_KEY_REUSED` (same key, different body).
- **Idempotent?** Only **when the client sends an `Idempotency-Key`**. Without it, two requests are two tweets (like two people posting the same text). That is the correct, honest behavior: the server cannot know a retry from a deliberate repeat.
- **Why the 409 on a reused key with a different body:** it almost certainly means a client bug; guessing which tweet was meant would hide it.

## 6.6 `GET /users/{id}/timeline?limit=20&before=123` — home timeline
- **Purpose:** newest-first list of tweets from the user and the people they follow, from both delivery paths.
- **Query:** `limit` 1–50 (default 20). `before` is a tweet id: "only tweets older than this" (cursor). Omit it for the first page.
- **Success `200`:**
  ```json
  {"userId":2,"items":[
    {"tweetId":3,"authorId":1,"authorHandle":"ada","body":"…","delivery":"PULL","source":"PULLED","createdAt":"…"},
    {"tweetId":2,"authorId":1,"authorHandle":"ada","body":"…","delivery":"PUSH","source":"INBOX","createdAt":"…"}],
   "nextBefore":2}
  ```
  `source` tells you which path produced the item. `nextBefore` is the value to send as `before` for the next page; `null` means no more.
- **Errors:** `400 INVALID_LIMIT`, `400 INVALID_BEFORE`, `404 USER_NOT_FOUND`.
- **Idempotent:** yes (a read).
- **Why cursor and not page numbers:** with `?page=2`, a new tweet arriving between requests shifts every row down by one, so you would see a tweet twice or skip one. "Older than id 2" always continues exactly where you stopped.

## 6.7 `GET /health`
Runs `SELECT 1`. `200 {"status":"ok"}` or `503 DATABASE_UNAVAILABLE`. Used by you (and by a load balancer in real life).

## 6.8 How the APIs cover the user story (Part 1.4)

| Story step | API call |
|---|---|
| Bob signs up | `POST /users` |
| Bob follows Eve and Ada | `PUT /users/2/following/5`, `PUT /users/2/following/1` |
| Eve posts (push) / Ada posts (pull) | `POST /users/5/tweets`, `POST /users/1/tweets` |
| Bob opens his timeline | `GET /users/2/timeline` |
| Bob unfollows Ada | `DELETE /users/2/following/1` |

I did **not** add endpoints for delete tweet, edit, like, search, or "who follows me". The project does not need them.

---

# PART 7 — Database and data model

## 7.1 ER diagram

```mermaid
erDiagram
    USERS ||--o{ FOLLOWS : "follower_id"
    USERS ||--o{ FOLLOWS : "followee_id"
    USERS ||--o{ TWEETS : "author_id"
    USERS ||--o{ TIMELINE_ENTRIES : "user_id (inbox owner)"
    TWEETS ||--o{ TIMELINE_ENTRIES : "tweet_id"

    USERS {
        bigint id PK
        varchar handle "unique, case-insensitive"
        varchar display_name
        int follower_count "counter, never negative"
        timestamptz created_at
    }
    FOLLOWS {
        bigint follower_id PK,FK
        bigint followee_id PK,FK
        timestamptz created_at
    }
    TWEETS {
        bigint id PK
        bigint author_id FK
        varchar body "1-280 chars"
        varchar delivery "PUSH or PULL (the feature)"
        int fan_out_rows "cost of delivery"
        varchar idempotency_key "unique per author when set"
        timestamptz created_at
    }
    TIMELINE_ENTRIES {
        bigint user_id PK,FK
        bigint tweet_id PK,FK
    }
```

## 7.2 Why each table exists

| Table | Purpose | How the unique feature changes it |
|---|---|---|
| `users` | Who exists. Holds the **follower counter** so the post path can decide in one primary-key read. | `follower_count` is the input of the rule. |
| `follows` | The social graph: one row = "A follows B". | `follows_followee_idx` powers the fan-out ("who follows B?"). The primary key powers the pull ("who does A follow?"). |
| `tweets` | The single source of truth for tweet content. | New columns `delivery` and `fan_out_rows`. Partial index `tweets_pull_idx`. |
| `timeline_entries` | The **precomputed** timeline ("inbox"): one row = "this tweet is in this user's feed". It is *derived* data (it can be rebuilt from `follows` + `tweets`). | Only `PUSH` tweets (and each author's own tweets) are written here. Celebrity tweets are *not*. |

I did not add a table for hashtags, likes, media, or sessions. Nothing in the project needs them.

## 7.3 Columns, constraints and why

The complete schema is in Part 12 (`db/schema.sql`). The decisions that matter:

| Choice | Why |
|---|---|
| `BIGINT GENERATED ALWAYS AS IDENTITY` ids | Roughly increasing numbers, so "newer" = "bigger id". `ALWAYS` stops application code from inserting its own id. |
| `follows` PK `(follower_id, followee_id)` | Prevents duplicate follows and makes follow idempotent. |
| `CHECK (follower_id <> followee_id)` | You cannot follow yourself, even if a bug skips the Java check. |
| `CHECK (follower_count >= 0)` | A counter bug cannot go negative silently. |
| `CHECK (delivery IN ('PUSH','PULL'))` | Only two paths exist. A typo is rejected by the database. |
| `VARCHAR(280)` + `CHECK (length(btrim(body)) > 0)` | Length limit and no all-space tweets, enforced even if Java is bypassed. |
| `UNIQUE INDEX users_handle_lower_uq ON users (lower(handle))` | `Ada` and `ada` are the same person. |
| `UNIQUE INDEX tweets_idempotency_uq ... WHERE idempotency_key IS NOT NULL` | One key per author. *Partial*, so the many tweets without a key are not constrained. |
| Foreign keys everywhere | A timeline row can never point to a missing tweet or user. |
| `timestamptz` | Stores an exact moment; avoids time zone confusion. |

## 7.4 Indexes and the queries they serve

| Query | Index used | Why |
|---|---|---|
| Fan-out: "who follows author X?" | `follows_followee_idx (followee_id)` | The PK starts with `follower_id`, so it cannot answer this. |
| Timeline INBOX: "newest rows for user U" | PK `(user_id, tweet_id)` scanned **backwards** | A B-tree can be read in reverse; no extra index and no sort. |
| Timeline PULL: "newest PULL tweets of author A" | `tweets_pull_idx (author_id, id DESC) WHERE delivery='PULL'` | Contains only celebrity tweets. It stays small however many normal tweets exist. |
| "Who does U follow?" | PK of `follows` | First column is `follower_id`. |
| Idempotent replay | `tweets_idempotency_uq` | Lookup by `(author_id, key)`. |

**Evidence.** I loaded a scratch database with 1,000,000 `PULL` tweets (50 celebrities), 1,000,000 `PUSH` tweets and about 1,020,000 timeline rows, then ran `EXPLAIN (ANALYZE, BUFFERS)` on the real timeline query for a user following 5 celebrities and 300 other accounts. The plan used:

- `Index Only Scan Backward using timeline_entries_pkey` (21 rows),
- `Index Scan using tweets_pull_idx` **once per followed account** (305 times; 300 found nothing),
- primary-key lookups into `tweets` and `users`,
- no full scan of `tweets`.

| Scratch-data scenario | Execution time |
|---|---|
| Reader's inbox spread across all tweet ids, follows 5 celebrities + 300 normal accounts | **0.79 ms** |
| Reader's inbox holds the oldest tweets (less friendly layout) | 2.2 ms |
| Same reader now follows 50 celebrities (20,000 `PULL` tweets each) | 5.3 ms |

What this proves: the *shape* of the plan is right, and the pull cost grows with the number of **accounts followed** and with **celebrities followed**. It is one machine, warm cache, synthetic data. It is **not** a throughput benchmark. (The `Seq Scan on follows` in the plan is only because my scratch `follows` table has 305 rows; a large table would use the primary key.)

**A mistake I made and fixed (worth telling in an interview).** My first version joined `tweets` *before* applying the `LIMIT` on the inbox side. On skewed data PostgreSQL chose a merge join that walked about 980,000 tweet rows (about 15,500 buffer reads). I rewrote it so the inbox is cut to one page of ids **first** (in a subquery with `LIMIT`) and only then joined. Same data: about 1,100 buffer reads. Lesson: do not trust a query shape just because it returns the right rows; read the plan.

## 7.5 Example rows (state after the demo)

`users` (first five):

| id | handle | follower_count |
|---|---|---|
| 1 | ada | 12 |
| 2 | bob | 0 |
| 3 | carol | 0 |
| 4 | dave | 0 |
| 5 | eve | 1 |

`tweets`:

| id | author_id | body | delivery | fan_out_rows | idempotency_key |
|---|---|---|---|---|---|
| 1 | 5 | Hello from eve | PUSH | 2 | |
| 2 | 1 | ada tweet 1 (before she is… | PUSH | 3 | |
| 3 | 1 | ada tweet 2 (celebrity, no… | PULL | 1 | |
| 4 | 5 | Posted once | PUSH | 2 | eve-post-001 |
| 7 | 5 | Sent 8 times, stored once | PUSH | 2 | race-key-1 |

Notice `fan_out_rows`: Eve's tweet cost 2 rows (Bob + Eve). Ada's first tweet cost 3 (Bob, Carol, Ada). Ada's celebrity tweet cost **1**. That single column *is* the unique feature, visible in SQL.

Notice the **missing ids 5 and 6**: when 8 identical requests raced, the losers asked for ids and then hit the unique key. PostgreSQL does not give a used id back. Ids are unique and increasing, **not gap-free**. That is normal and harmless.

## 7.6 Important SQL, explained simply

**Fan-out (one statement, no Java loop):**
```sql
INSERT INTO timeline_entries (user_id, tweet_id)
SELECT follower_id, ?        -- the new tweet id
FROM follows WHERE followee_id = ?;   -- the author
```
"For every follower of the author, add one row." One round trip, however many followers.

**Counter (atomic, cannot lose an update):**
```sql
UPDATE users SET follower_count = follower_count + 1 WHERE id = ? RETURNING follower_count;
```
The database reads and writes the number in one step under a row lock. Compare with the **broken** version "read the count in Java, add one, write it back": two requests read 5, both write 6, and one follow is lost.

**Safe retry (the unique index decides):**
```sql
INSERT INTO tweets (author_id, body, delivery, idempotency_key) VALUES (?, ?, ?, ?)
ON CONFLICT (author_id, idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING
RETURNING id, …;
```
If a row comes back, this request created the tweet. If nothing comes back, someone already used the key.

**Unfollow cleanup:**
```sql
DELETE FROM timeline_entries e USING tweets t
WHERE e.user_id = ? AND e.tweet_id = t.id AND t.author_id = ?;
```
"Remove from this reader's inbox every tweet written by that author."

**Home timeline (the heart of the feature):** shown in full in `TwitterRepository.readTimeline` (Part 12). In words: *(newest page of my inbox ids, joined to tweet and author)* **UNION ALL** *(for each account I follow, its newest PULL tweets, joined to the author)* **ORDER BY id DESC LIMIT n**. Each half is cut to `limit` first because the newest N of the merged list must come from the newest N of one of the halves.

## 7.7 Transactions and failures: mechanism by mechanism

| Failure scenario | What goes wrong without protection | Mechanism that prevents it |
|---|---|---|
| Server crashes between "save tweet" and "copy to followers" | A tweet exists that nobody sees, or only half see | **One transaction** around insert + fan-out. Crash → everything rolls back. |
| Two identical POSTs at the same instant (client retry) | Two tweets | Partial unique index. The second insert hits `DO NOTHING`. Tested: 8 parallel requests → 1 tweet. |
| 10 users follow Ada at the same instant | Counter reads the same old value, loses updates | `count = count + 1` is atomic. Tested: followerCount rose by exactly 10. |
| User follows twice (double click) | Counter inflated | PK stops the second row; Java increments only when the insert really happened. |
| Tweet delivered by both paths | Duplicate in timeline | `tweets.delivery` is stored; the two read halves select disjoint sets. |
| Follower count changes after posting | The tweet "moves" from push to pull and disappears | The decision is stored, never recomputed. |

**Isolation level.** I stay on PostgreSQL's default, `READ COMMITTED`. Each problem above is solved by a unique key or an atomic update, which are correct at that level. A higher level (`SERIALIZABLE`) would add retries and complexity without fixing anything we have.

**A known gap (stated, not hidden):** if someone follows Ada *while* Ada's `PUSH` fan-out statement is running, that follower may miss that one tweet, because the statement sees the followers that existed when it started. For a social feed this is acceptable; for money it would not be.

---

# PART 8 — Low-level design and request flows

## 8.1 Classes and responsibilities

| Class | Responsibility | Talks to |
|---|---|---|
| `Main` | Reads settings, builds the objects, starts the server | everything (wiring only) |
| `Api` | Routes, JSON in/out, HTTP status codes | `TwitterService`, `Db` (health check only) |
| `TwitterService` | Business rules, transactions | `TwitterRepository`, `DeliveryPolicy`, `Db` |
| `DeliveryPolicy` | The unique feature's rule | none |
| `TwitterRepository` | All SQL | JDBC `Connection` it is handed |
| `Db` | Connections, commit/rollback | PostgreSQL driver |
| `Failure` | An error with an HTTP status and a code | thrown by service, caught by `Api` |
| `Models` | Records for requests, responses, rows | everyone |

```mermaid
classDiagram
    class Main
    class Api {
        -TwitterService service
        -Db db
        +start(port)
        +stop()
        -route(exchange) Reply
    }
    class TwitterService {
        -Db db
        -TwitterRepository repo
        -DeliveryPolicy policy
        +createUser(req) UserView
        +getUser(id) UserView
        +follow(a,b) FollowResult
        +unfollow(a,b) FollowResult
        +postTweet(author, body, key) PostResult
        +timeline(user, before, limit) TimelinePage
    }
    class DeliveryPolicy {
        -int celebrityThreshold
        +choose(followerCount) Delivery
        +isCelebrity(followerCount) boolean
        +threshold() int
    }
    class TwitterRepository {
        +insertUser() +findUser()
        +insertFollow() +deleteFollow()
        +adjustFollowerCount()
        +deleteInboxEntriesFromAuthor()
        +insertTweet() +findTweetByKey()
        +insertOwnEntry() +fanOutToFollowers()
        +recordFanOutRows() +readTimeline()
    }
    class Db {
        +read(work) T
        +inTransaction(work) T
    }
    class Failure
    class Models
    Main --> Api
    Main --> TwitterService
    Main --> Db
    Api --> TwitterService
    TwitterService --> TwitterRepository
    TwitterService --> DeliveryPolicy
    TwitterService --> Db
    TwitterService ..> Failure : throws
    Api ..> Failure : catches
    TwitterRepository ..> Models
    TwitterService ..> Models
```

## 8.2 Which layer does what

- **API/controller layer (`Api`).** The receptionist. It decides *which* operation was asked for and speaks HTTP. It never decides whether a tweet is allowed.
- **Business logic layer (`TwitterService`).** The manager. It checks the rules, starts the transaction, calls the repository in the right order, and builds the answer.
- **Database access layer (`TwitterRepository`).** The clerk. It runs one SQL statement per method and returns plain objects.
- **Where validation happens.** Three layers, on purpose. `Api` checks shape (valid JSON, known fields, numeric ids, body size). `TwitterService` checks business rules (length, empty, self-follow, key format, limit range). PostgreSQL checks the rules that must **never** break (`CHECK`, `UNIQUE`, `FOREIGN KEY`).
- **Where the unique feature's rule belongs.** The *decision* is in `DeliveryPolicy` (pure Java, no database). The *use* of the decision is in `TwitterService.postTweet`. The *storage* of the decision is `tweets.delivery`. The *merge* is `TwitterRepository.readTimeline`.

## 8.3 Flow 1 — a normal successful request (Eve posts, PUSH)

```mermaid
sequenceDiagram
    participant C as Client
    participant A as Api
    participant S as TwitterService
    participant P as DeliveryPolicy
    participant R as TwitterRepository
    participant D as PostgreSQL
    C->>A: POST /users/5/tweets {"body":"Hello from eve"}
    A->>S: postTweet(5, body, null)
    S->>D: BEGIN
    S->>R: findUser(5)
    R->>D: SELECT … FROM users WHERE id=5
    D-->>R: follower_count = 1
    S->>P: choose(1)
    P-->>S: PUSH
    S->>R: insertTweet(…, PUSH, null)
    R->>D: INSERT INTO tweets … RETURNING id
    S->>R: insertOwnEntry(5, 1)
    S->>R: fanOutToFollowers(1, 5)
    R->>D: INSERT INTO timeline_entries SELECT follower_id, 1 FROM follows WHERE followee_id=5
    D-->>R: 1 row (Bob)
    S->>R: recordFanOutRows(1, 2)
    S->>D: COMMIT
    S-->>A: PostResult(PUSH, rows=2)
    A-->>C: 201 {"delivery":"PUSH","timelineRowsWritten":2,…}
```

## 8.4 Flow 2 — the unique feature (Ada posts, PULL; Bob reads)

```mermaid
sequenceDiagram
    participant C as Client
    participant S as TwitterService
    participant P as DeliveryPolicy
    participant D as PostgreSQL
    C->>S: POST /users/1/tweets (via Api)
    S->>D: BEGIN; SELECT follower_count (=3)
    S->>P: choose(3)
    P-->>S: PULL
    S->>D: INSERT tweet (delivery='PULL')
    S->>D: INSERT own timeline row only
    Note over S,D: fanOutToFollowers is NOT called
    S->>D: UPDATE tweets SET fan_out_rows=1; COMMIT
    S-->>C: 201 delivery=PULL, timelineRowsWritten=1
    C->>S: GET /users/2/timeline
    S->>D: one SQL: INBOX half UNION ALL PULLED half, ORDER BY id DESC LIMIT
    D-->>S: tweet 3 (PULLED), tweet 2 (INBOX), tweet 1 (INBOX)
    S-->>C: 200 items + nextBefore
```

## 8.5 Flow 3 — an invalid request

`POST /users/5/tweets` with a 281-character body:

1. `Api` reads the JSON fine and calls `postTweet`.
2. `validateBody` counts code points: 281 > 280 → throws `Failure(400, "TWEET_TOO_LONG")`. **No transaction is opened and PostgreSQL is not contacted.**
3. `Api.handle` catches `Failure`, writes `400 {"error":"TWEET_TOO_LONG","message":"A tweet can have at most 280 characters"}`.

Cheap checks run first so bad input never costs a database connection.

## 8.6 Flow 4 — a concurrent action that matters: 8 identical posts at once

Eight clients send the same `Idempotency-Key: race-key-1` and body at the same instant (a retry storm).

```mermaid
sequenceDiagram
    participant T1 as Request 1
    participant T2 as Requests 2..8
    participant D as PostgreSQL
    T1->>D: BEGIN; INSERT tweet … ON CONFLICT DO NOTHING
    T2->>D: BEGIN; INSERT tweet … ON CONFLICT DO NOTHING
    Note over D: all 8 target the same (author_id, key) in the unique index
    D-->>T1: row inserted (this one wins)
    D-->>T2: waits for T1's transaction, then "conflict" → no row returned
    T1->>D: fan-out; COMMIT
    D-->>T1: committed
    T2->>D: SELECT tweet by (author, key)
    D-->>T2: the winner's tweet
    Note over T2: same body? yes → 200 replayed=true
```

Result I observed: **one `201`, seven `200`, one tweet row** (Part 13). If a loser had sent a different body with the same key, it would get `409 IDEMPOTENCY_KEY_REUSED`.

---

# PART 9 — System design deep dive

Format for each topic: **Problem → Example → Chosen design → Why it works → Trade-off → At larger scale.**

## 9.1 Where is the bottleneck?

- **Problem.** Something runs out first as traffic grows.
- **Example.** 100,000 timeline reads/s at peak (Part 4).
- **Chosen design.** Precompute timelines for normal users (push) so a read is "newest page of my inbox" plus a few lookups. Skip fan-out for celebrities (pull) so a write never costs millions of rows.
- **Why it works.** Reads become bounded work; writes become bounded work (≤ threshold + 1 rows per tweet).
- **Trade-off.** Write cost for normal users (200 rows per tweet) and a per-followed-account lookup on every read.
- **Larger scale.** Likely order of pain: (1) the single PostgreSQL primary's write load from fan-out rows; (2) read load on `timeline_entries`; (3) the hot `follower_count` row of famous accounts. Measure before fixing (Part 11).

## 9.2 How do indexes affect the important queries?

- **Problem.** A query that scans a table instead of using an index becomes slower as data grows.
- **Example.** Without `follows_followee_idx`, "who follows Eve?" scans the whole `follows` table on every tweet.
- **Chosen design.** One index per access path (Part 7.4), including a **partial** index containing only `PULL` tweets.
- **Why it works.** The partial index holds only celebrity tweets, so it stays small and the pull lookups stay fast even with a billion normal tweets. The primary key of `timeline_entries` is already the "newest first for user U" index.
- **Trade-off.** Every index slows inserts a little and uses disk. `timeline_entries` is the hottest write table, so I gave it **no extra index**.
- **Larger scale.** Indexes get large; you partition by time or user and trim old rows.

## 9.3 What happens when requests arrive at the same time?

- **Problem.** Two requests change the same thing together.
- **Example.** 10 follows of the same account; 8 identical posts.
- **Chosen design.** Let the database arbitrate: unique indexes, atomic `count = count + 1`, `INSERT … ON CONFLICT DO NOTHING`.
- **Why it works.** The database serializes conflicting changes to one row or one key; Java does not need locks.
- **Trade-off.** Updates to one counter row queue up. Throughput on a single hot row is limited. Measured correctness, not speed: 10 parallel follows ended at exactly +10.
- **Larger scale.** Shard counters (several sub-counters per account, summed on read) or compute counts asynchronously and accept a slightly late number. Then the celebrity decision uses an *approximate* count, which is fine for a threshold.

## 9.4 Where is a transaction needed?

- **Problem.** A multi-step change must not stop halfway.
- **Example.** "Insert tweet + insert N timeline rows + record cost" or "insert follow + bump counter + clean inbox".
- **Chosen design.** One `db.inTransaction` per operation, started in the **service** (never in the repository).
- **Why it works.** All-or-nothing commit. A crash leaves no tweet without copies and no counter without its follow row.
- **Trade-off.** A PUSH post holds its transaction open for the whole fan-out. With a huge follower list that is long, which is another reason for the threshold.
- **Larger scale.** Move fan-out to a queue: store the tweet in one small transaction, then workers copy in batches. You gain latency and lose the all-or-nothing guarantee, so you must then handle retries and partial delivery yourself.

## 9.5 What if the database is unavailable?

- **Problem.** Connection fails or the server restarts.
- **Example.** I stopped PostgreSQL and called the API.
- **Chosen design.** `Db` sets a 3-second connect timeout and a 30-second socket timeout. `Failure.fromSql` maps SQLState class `08` and `57P01` to `503 DATABASE_UNAVAILABLE`; other SQL errors become `500` without leaking SQL.
- **Why it works.** Requests fail fast with a clear, retryable answer instead of hanging, and the app recovered by itself when PostgreSQL came back (`/health` returned 200 again). A write in progress rolls back, so nothing is half saved.
- **Trade-off.** No retry or queue: while the database is down, posts are rejected, not buffered.
- **Larger scale.** Replicas with automatic failover, connection pooling with health checks, and clients that retry with backoff **using the same `Idempotency-Key`**.

## 9.6 How are invalid and duplicate requests handled?

- **Problem.** Bad input, replays, typos.
- **Example.** 281 characters; `{"bodyy": …}`; same key twice; follow twice.
- **Chosen design.** Check cheap things first in Java; reject unknown JSON fields; use idempotent follow/unfollow; use `Idempotency-Key` for posts; database constraints as the last guard.
- **Why it works.** Callers get precise codes (`TWEET_TOO_LONG`, `IDEMPOTENCY_KEY_REUSED`…); duplicates become harmless.
- **Trade-off.** Without a key, a repeated post is a new tweet. The server cannot guess intent.
- **Larger scale.** Store keys with an expiry (for example 24 hours) so the key table does not grow forever. Here keys live as long as the tweet.

## 9.7 What data must stay consistent?

| Must be consistent | Held together by |
|---|---|
| `follows` rows and `users.follower_count` | One transaction + increment only on real insert |
| A tweet and its timeline rows | One transaction |
| A tweet and exactly one delivery path | `tweets.delivery` stored once, disjoint read halves |
| Unfollow and what you see | Inbox delete + pull join on `follows`, one transaction |

Verified: after the demo and both races, `follower_count` equalled `count(*)` of follow rows for every user.

## 9.8 How do we avoid losing or corrupting information?

Transactions (no half writes), constraints (no invalid rows), foreign keys (no dangling pointers), a named Docker volume (data survives `docker compose down`), and `timeline_entries` being **rebuildable** from `follows` + `tweets`, so a lost or damaged inbox is an inconvenience, not a data loss. The tweet table is the only copy of tweet text, so it is the thing to back up. **No backup is configured in the project.**

## 9.9 How does it behave as users and data grow?

- **Problem.** Tables get big; some queries stop being bounded.
- **Chosen design.** Every read query has a `LIMIT` and an index. Cursor paging never uses `OFFSET`, whose cost grows with how deep you scroll.
- **Trade-off.** `timeline_entries` has no retention; it grows without bound. `follower_count` stays correct but is a hot row.
- **Larger scale.** Keep only the newest few hundred inbox rows per user, partition `tweets` by time, then shard by user id (Part 11).

## 9.10 What is simple now, and what triggers a redesign?

| Simple now | Trigger to change it | Change |
|---|---|---|
| One PostgreSQL, one app | p95 timeline read time or CPU on the primary stays high | Add read replicas for timeline reads |
| New connection per call | Connection time shows up in latency, or `too many connections` errors | Add a connection pool |
| Fan-out inside the post transaction | Post latency for large `PUSH` fan-outs | Queue + workers |
| Threshold from a counter | Counter row is a hot spot | Sharded or async counters |
| Per-followed-account probe on read | Reads slow for users following thousands of accounts | Flag accounts that have PULL tweets (Part 11) |
| No trimming | Disk growth of `timeline_entries` | Retention job / cap per user |

---

# PART 10 — Failures, edge cases and trade-offs

## 10.1 Concrete failure and edge-case scenarios

| # | Scenario | What the user sees | What the system does |
|---|---|---|---|
| 1 | Phone loses signal after tapping "Tweet"; the app retries with the same `Idempotency-Key` | One tweet, not two | Second request gets `200 replayed:true` with the original tweet |
| 2 | Retry reuses the key but the text was edited | An error | `409 IDEMPOTENCY_KEY_REUSED`; nothing stored |
| 3 | Server dies in the middle of Eve's fan-out | After restart, the tweet is either fully there or not there | The transaction never committed; PostgreSQL discards it |
| 4 | Ada has 2 followers, tweets (PUSH), then gets a third and tweets (PULL), then loses one and tweets (PUSH) | All three appear once, in order | Each tweet remembers its own `delivery` |
| 5 | Bob follows Ada, Ada's older PUSH tweets are **not** in Bob's inbox | Bob sees only Ada's *PULL* tweets and new tweets | Known limitation: no backfill (see 10.3) |
| 6 | Ada has 3 followers, one unfollows, Ada's follower count is now 2 | Her old celebrity tweets are still visible to remaining followers | The old `PULL` tweets stay `PULL` and are still pulled. I saw this in the demo: after Bob left, `celebrity` showed `false` again, yet Carol and Dave still saw tweet 3 |
| 7 | 10 people follow Ada at once | Counter increases by exactly 10 | Atomic increment; tested |
| 8 | The user double-clicks "Follow" | Followed once, count +1 | `ON CONFLICT DO NOTHING` + increment only when inserted |
| 9 | User unfollows, then scrolls an old cached page that still contains the author's tweet | Old page shows it; a refresh does not | Server state is correct; client caches are the client's problem |
| 10 | Reader follows 50 celebrities | Timeline is slower | 5.3 ms in my scratch test vs 0.8 ms; fix in Part 11 |
| 11 | Database is down | `503 DATABASE_UNAVAILABLE` | Fast failure; recovers by itself |
| 12 | Tweet ids have gaps (5, 6 missing) | Nothing visible | Normal: rejected inserts consume ids |
| 13 | A tweet commits after a newer one (higher id committed first) and a reader already loaded the newer page | That one tweet may be missed in that scroll session | Accepted limitation (ids are assigned at insert, not commit) |
| 14 | Emoji in a tweet | Counts as 1 character | Length is counted in code points |

## 10.2 Design alternatives compared

### a) Push vs pull vs hybrid

| | **Push (fan-out on write)** | **Pull (fan-out on read)** | **Hybrid (chosen)** |
|---|---|---|---|
| In simple words | Copy each tweet into every follower's timeline when posted | Build the timeline from scratch every time someone reads | Push for normal users, pull for celebrities |
| Benefit | Reads are very cheap | Writes are very cheap; no wasted copies for people who never read | Cheap reads for most, bounded writes for all |
| Cost | Writes explode for popular accounts; wasted copies for inactive followers | Every read touches every followed account | Two code paths to keep consistent; one more rule to tune |
| When the other is right | — | Small system, or very write-heavy | Push-only if no account is huge; pull-only for a tiny app |

### b) Counter column vs `COUNT(*)` on `follows`

- **Counter (chosen):** one primary-key read at post time; must be kept in sync (we do it in the same transaction). A hot row for famous accounts.
- **`COUNT(*)`:** always right, never drifts, but counting millions of rows on **every post** is slow.
- Use `COUNT(*)` when accounts are small or the count is needed rarely; use counters when it is on the hot path.

### c) Store the delivery choice per tweet vs recompute at read time

- **Stored (chosen):** a tweet never changes path, so no duplicates and no vanishing tweets when counts change. Costs one small column.
- **Recompute ("is the author a celebrity *now*?"):** no column, but every threshold crossing would make old tweets appear or disappear, or appear twice. Do not do this.

### d) Cursor vs page numbers (`OFFSET`)

- **Cursor (chosen):** stable under new tweets; cost does not grow with depth.
- **OFFSET:** simple, but shifts when tweets arrive and gets slower the deeper you go.

### e) Fan-out inside the post transaction vs through a queue

- **Inside (chosen):** all-or-nothing, easy to reason about. The post waits for the fan-out; large fan-outs are slow.
- **Queue + workers [FUTURE]:** post returns fast and fan-out scales out. You must now handle retries, duplicates, ordering and "tweet exists but is not delivered yet".

### f) Delete the inbox rows on unfollow vs filter on read

- **Delete (chosen):** reads stay simple and cheap; unfollow does more work, proportional to what that reader has from that author.
- **Filter on read** (join `follows` for every inbox row): unfollow is trivial, but every read gets a bigger join. Choose it if unfollows are very frequent and inboxes are huge.

### g) Order by tweet id vs by timestamp

- **Id (chosen):** one integer, the primary key order, perfect for cursors and no ties.
- **Timestamp:** two tweets can share one; you need `(created_at, id)` as a cursor. Good if ids are not time-ordered (for example random UUIDs).

## 10.3 Honest limitations of the working project

1. **No backfill:** following someone does not copy their older normal tweets into your inbox.
2. **No retention:** `timeline_entries` grows forever.
3. **No authentication:** anyone can act as any user id.
4. **No tweet delete/edit:** we never have to clean inboxes after a delete.
5. **A user following many accounts pays one lookup per account on every read.**
6. **Hot counter row** for very famous accounts.
7. **New connection per call**, no pool, so absolute throughput is low. I did not benchmark it.
8. **Fan-out snapshot:** a follower who follows during a fan-out may miss that one tweet.
9. **Threshold is a count.** A real system might also look at activity, or let the operator pin an account to PULL.
10. **Not load-tested**, and a crash in the middle of a fan-out was not simulated (Part 14).

---

# PART 11 — How the design could scale

## Stage 1 — What the Java + PostgreSQL version can reasonably handle

One app process and one PostgreSQL server will serve a demo, a class project, or a small product comfortably. **I have not measured its throughput.** All I measured is single-query time (about 1 ms) on a million-row scratch dataset and correctness under small races (8–10 parallel requests). Do not turn that into a requests-per-second claim.

## Stage 2 — What becomes slow or fragile first

In my expected order:

1. **Connection handling.** A new JDBC connection per request is costly (this shows up first and is cheap to fix).
2. **Write amplification from PUSH.** A threshold of, say, 100,000 still allows 100,001 rows in one transaction. Post latency and WAL (write-ahead log) volume rise.
3. **`timeline_entries` size and write rate.** It is the biggest and hottest table.
4. **Read cost for users who follow many accounts** (one lookup per followed account).
5. **The hot `follower_count` row** of a very famous account during a follow spike.

## Stage 3 — What to measure to confirm

| Suspicion | Measure |
|---|---|
| Connections | Time to open a connection vs total request time; PostgreSQL `max_connections` errors |
| Fan-out cost | p95 post latency grouped by `fan_out_rows` (the column already exists!) |
| Inbox growth | `pg_total_relation_size('timeline_entries')` per day; rows per user |
| Read cost | p95 timeline latency vs number of accounts followed; `EXPLAIN (ANALYZE, BUFFERS)` of `readTimeline` |
| Hot row | Lock wait time on `users` (`pg_stat_activity`, `pg_locks`) during follow spikes |

## Stage 4 — The first practical improvements

1. **Add a connection pool** (still Java + PostgreSQL).
2. **Flag accounts that have ever posted a PULL tweet** (for example `users.has_pull_tweets`, set once, never reset), and make the pull half join only those followees. This removes the "one lookup per followed account" cost and leaves one per followed *celebrity*. Cost: one more column that must be set in the same transaction as the first PULL tweet.
3. **Cap and trim inbox rows** (keep the newest few hundred per user); older timeline pages can be rebuilt from `tweets` with the pull query. Cost: deep scrolling is slower.
4. **Read replicas** for timeline reads. Cost: replication lag, so "I just posted and I do not see it" unless you read your own writes from the primary.

## Stage 5 — Later changes at a much larger scale **[FUTURE]**

| Change | Solves | Costs |
|---|---|---|
| Message queue + fan-out workers | Slow posts, bursty fan-out | Delivery delay, retries, duplicates, ordering, harder debugging |
| In-memory timeline cache | Read latency and database load | Cache invalidation, memory cost, warm-up, a second source of truth |
| Shard `timeline_entries` and `follows` by user id | Single-server limits | Cross-shard queries, resharding, operational complexity |
| Shard `tweets` by time or id | Table size | Hot recent shard |
| Sharded or asynchronous counters | Hot counter row | Counts become approximate or late |
| Separate search and trends systems | Different workloads | More systems, eventual consistency |
| Multi-region | Latency and availability | Replication conflicts, much higher cost |

**Rule of thumb:** each of these is a trade, not an upgrade. A cache that returns stale or missing data is worse than a fast database. Add a component only after a Stage 3 measurement points at the exact problem it solves.

---

# PART 12 — Complete working Java project

**Stack:** Java 17 (JDK's built-in `HttpServer`), JDBC with the PostgreSQL driver and Jackson for JSON (the only two libraries), PostgreSQL 17, Docker Compose. Spring Boot is allowed by the brief but not used: with seven endpoints, the plain JDK keeps every step visible. No test framework is included; `scripts/verify.sh` is the automated end-to-end test, and GitHub Actions runs it on every push.

## 12.1 Folder tree

```text
twitter/
├── GUIDE.md                  # this guide
├── README.md                 # short overview and quick start
├── VERIFICATION.md           # what was actually run, and what was not
├── pom.xml
├── Dockerfile
├── compose.yaml
├── .dockerignore
├── .gitignore
├── .gitattributes
├── .github/workflows/
│   └── test.yml              # runs verify.sh on GitHub
├── db/
│   └── schema.sql
├── scripts/
│   ├── demo.sh               # shows the behavior
│   └── verify.sh             # checks it: pass/fail
└── src/main/java/learning/twitter/
    ├── Main.java
    ├── Api.java                  ← HTTP layer
    ├── TwitterService.java       ← business rules, transactions, runs the feature
    ├── DeliveryPolicy.java       ← THE UNIQUE FEATURE'S RULE
    ├── TwitterRepository.java    ← all SQL (fan-out and the merged timeline)
    ├── Db.java                   ← connections and transactions
    ├── Failure.java
    └── Models.java
```

**Read in this order:** `schema.sql` → `DeliveryPolicy` → `TwitterService` → `TwitterRepository` → `Db` → `Api` → the rest. The code below is copied from the files on disk by a script, so it is exactly what I compiled and ran.

---

## 12.2 `db/schema.sql`

- **Importance:** without it there are no tables and every request fails. It is also where the rules that must never break (keys, checks, unique indexes) live.
- **Purpose:** creates `users`, `follows`, `tweets`, `timeline_entries` and their indexes.
- **Connections:** mounted into the PostgreSQL container by `compose.yaml` and run once on first start. Every SQL statement in `TwitterRepository` depends on these names.
- **What to notice:** the column `tweets.delivery` (the feature's memory), the **partial** index `tweets_pull_idx`, and that `timeline_entries` has only its primary key as an index (it is the hottest table, so each extra index would slow every fan-out).

```sql
-- Runs once, when the PostgreSQL data volume is empty (see compose.yaml).
-- Four tables. Read them in this order: users -> follows -> tweets -> timeline_entries.

CREATE TABLE users (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    handle         VARCHAR(30) NOT NULL CHECK (handle ~ '^[A-Za-z0-9_]{1,30}$'),
    display_name   VARCHAR(60) NOT NULL CHECK (length(btrim(display_name)) > 0),
    -- Kept as a counter so the post path can decide "celebrity or not" with one primary-key read
    -- instead of counting millions of follows rows. The service updates it in the same
    -- transaction as the follows row, so the two cannot drift apart.
    follower_count INT         NOT NULL DEFAULT 0 CHECK (follower_count >= 0),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- Handles are case-insensitive: "Ada" and "ada" are the same person.
CREATE UNIQUE INDEX users_handle_lower_uq ON users (lower(handle));

CREATE TABLE follows (
    follower_id BIGINT      NOT NULL REFERENCES users (id),
    followee_id BIGINT      NOT NULL REFERENCES users (id),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- The primary key is also what makes "follow" safe to repeat: a second insert is a no-op.
    PRIMARY KEY (follower_id, followee_id),
    CHECK (follower_id <> followee_id)
);
-- The primary key answers "who does X follow?". Fan-out needs the opposite question,
-- "who follows X?", so it gets its own index.
CREATE INDEX follows_followee_idx ON follows (followee_id);

CREATE TABLE tweets (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    author_id       BIGINT       NOT NULL REFERENCES users (id),
    body            VARCHAR(280) NOT NULL CHECK (length(btrim(body)) > 0),
    -- THE UNIQUE FEATURE'S MEMORY. How this tweet reaches readers is decided once, at post time,
    -- and written down here:
    --   PUSH = copied into each follower's timeline_entries rows
    --   PULL = author was a celebrity; followers fetch it at read time
    -- Because it is stored per tweet, a tweet is never delivered by both paths (no duplicates),
    -- even if the author later crosses the celebrity threshold in either direction.
    delivery        VARCHAR(4)   NOT NULL CHECK (delivery IN ('PUSH', 'PULL')),
    -- How many timeline_entries rows this tweet cost to write. Makes the cost of fan-out visible in psql.
    fan_out_rows    INT          NOT NULL DEFAULT 0 CHECK (fan_out_rows >= 0),
    idempotency_key VARCHAR(64),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);
-- Same key from the same author means the same tweet. Partial: tweets without a key are not constrained.
CREATE UNIQUE INDEX tweets_idempotency_uq ON tweets (author_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
-- The read path asks: "newest PULL tweets from these authors". Only celebrity tweets are in this index,
-- so it stays small however many normal tweets exist.
CREATE INDEX tweets_pull_idx ON tweets (author_id, id DESC) WHERE delivery = 'PULL';

-- Each user's precomputed home timeline ("inbox"). One row = "this tweet is in this user's feed".
-- The author gets a row for their own tweet too, so you always see what you posted.
CREATE TABLE timeline_entries (
    user_id  BIGINT NOT NULL REFERENCES users (id),
    tweet_id BIGINT NOT NULL REFERENCES tweets (id),
    -- This key doubles as the read index: (user_id, tweet_id DESC) is exactly
    -- "newest tweets for this user", and PostgreSQL can scan a B-tree index backwards.
    PRIMARY KEY (user_id, tweet_id)
);
```

---

## 12.3 `DeliveryPolicy.java` — the unique feature's rule

- **Importance:** this *is* the decision "push or pull". Without it, every tweet would take the same path and the feature would not exist.
- **Purpose:** turns a follower count into `PUSH` or `PULL`. Nothing else.
- **Connections:** created in `Main` with the threshold from `CELEBRITY_THRESHOLD`; called by `TwitterService.postTweet` (to choose) and `TwitterService.view` (to show `celebrity` on a profile). Its result is stored in `tweets.delivery`.
- **What to notice:** it has no database code, so you can explain and test it in isolation. The comment on `choose` explains why a threshold crossing is harmless.

```java
package learning.twitter;

import learning.twitter.Models.Delivery;

/**
 * The unique feature's rule, in one place: "Celebrity-aware hybrid fan-out".
 *
 * A normal author's tweet is copied into every follower's inbox when it is posted (PUSH), so
 * reading a timeline is cheap. A celebrity's tweet is NOT copied, because one tweet from an
 * account with millions of followers would mean millions of inserts. Followers fetch it when
 * they read instead (PULL).
 *
 * The rule is deliberately tiny and has no database code, so you can test and explain it alone.
 */
final class DeliveryPolicy {

    private final int celebrityThreshold;

    DeliveryPolicy(int celebrityThreshold) {
        if (celebrityThreshold < 1) {
            throw new IllegalArgumentException("celebrityThreshold must be at least 1");
        }
        this.celebrityThreshold = celebrityThreshold;
    }

    /**
     * Uses the follower count at the moment of posting. A tweet posted one follower before the
     * threshold is still PUSH, and that is fine: the tweet remembers how it was delivered
     * (tweets.delivery), so later changes in follower count never break it.
     */
    Delivery choose(int followerCount) {
        return isCelebrity(followerCount) ? Delivery.PULL : Delivery.PUSH;
    }

    boolean isCelebrity(int followerCount) {
        return followerCount >= celebrityThreshold;
    }

    int threshold() {
        return celebrityThreshold;
    }
}
```

**Explained:** `final class` means no one can subclass it, and it is package-private (no `public`) because only classes in `learning.twitter` need it. `Delivery` comes from `Models`. The method `choose` is a one-line `? :` (ternary) decision.

---

## 12.4 `TwitterService.java` — business rules and transactions

- **Importance:** the brain. It decides what is allowed, in what order the database steps happen, and where each transaction starts and ends. Without it, rules would leak into HTTP code or SQL.
- **Purpose:** one method per use case: create user, follow, unfollow, post tweet, read timeline.
- **Connections:** called by `Api`; uses `DeliveryPolicy` (decision), `TwitterRepository` (SQL), `Db` (transactions), throws `Failure` (errors).
- **What to notice:** `postTweet` is the feature in one place: read count → choose → insert → copy or not, all inside one `db.inTransaction`. In `follow`, the counter moves only if the insert really created a row.

```java
package learning.twitter;

import learning.twitter.Models.CreateUserRequest;
import learning.twitter.Models.Delivery;
import learning.twitter.Models.FollowResult;
import learning.twitter.Models.PostResult;
import learning.twitter.Models.TimelineItem;
import learning.twitter.Models.TimelinePage;
import learning.twitter.Models.TweetRow;
import learning.twitter.Models.UserRow;
import learning.twitter.Models.UserView;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The business rules, and the owner of every transaction boundary.
 * Rule of thumb: if a rule can be explained without mentioning SQL, it belongs here.
 */
final class TwitterService {

    static final int MAX_TWEET_CHARS = 280;
    static final int DEFAULT_PAGE = 20;
    static final int MAX_PAGE = 50;

    private static final Pattern HANDLE = Pattern.compile("[A-Za-z0-9_]{1,30}");
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private final Db db;
    private final TwitterRepository repo;
    private final DeliveryPolicy policy;

    TwitterService(Db db, TwitterRepository repo, DeliveryPolicy policy) {
        this.db = db;
        this.repo = repo;
        this.policy = policy;
    }

    // ---------------------------------------------------------------- users

    UserView createUser(CreateUserRequest request) throws SQLException {
        if (request == null || request.handle() == null || !HANDLE.matcher(request.handle()).matches()) {
            throw Failure.badRequest("INVALID_HANDLE", "handle must be 1-30 letters, digits or underscores");
        }
        String displayName = request.displayName() == null ? "" : request.displayName().strip();
        if (displayName.isEmpty() || displayName.length() > 60) {
            throw Failure.badRequest("INVALID_DISPLAY_NAME", "displayName must be 1-60 characters");
        }
        UserRow created = db.inTransaction(c -> repo.insertUser(c, request.handle(), displayName))
                .orElseThrow(() -> Failure.conflict("HANDLE_TAKEN", "That handle is already in use"));
        return view(created);
    }

    UserView getUser(long id) throws SQLException {
        return view(db.read(c -> requireUser(c, id)));
    }

    // -------------------------------------------------------------- follows

    /** Idempotent: following someone you already follow succeeds with changed=false. */
    FollowResult follow(long followerId, long followeeId) throws SQLException {
        rejectSelfFollow(followerId, followeeId);
        return db.inTransaction(c -> {
            requireUser(c, followerId);
            UserRow followee = requireUser(c, followeeId);
            boolean created = repo.insertFollow(c, followerId, followeeId);
            // The counter moves only when the follows row really appeared, inside the same
            // transaction. A repeated request therefore cannot inflate the count.
            int count = created ? repo.adjustFollowerCount(c, followeeId, +1) : followee.followerCount();
            return new FollowResult(followerId, followeeId, true, created, count);
        });
    }

    /** Idempotent too: unfollowing someone you do not follow succeeds with changed=false. */
    FollowResult unfollow(long followerId, long followeeId) throws SQLException {
        rejectSelfFollow(followerId, followeeId);
        return db.inTransaction(c -> {
            requireUser(c, followerId);
            UserRow followee = requireUser(c, followeeId);
            boolean removed = repo.deleteFollow(c, followerId, followeeId);
            int count = followee.followerCount();
            if (removed) {
                count = repo.adjustFollowerCount(c, followeeId, -1);
                // PUSH tweets already sit in the former follower's inbox, so they must be removed.
                // PULL tweets disappear by themselves: the read query needs a follows row.
                repo.deleteInboxEntriesFromAuthor(c, followerId, followeeId);
            }
            return new FollowResult(followerId, followeeId, false, removed, count);
        });
    }

    // --------------------------------------------------------------- tweets

    /**
     * Post a tweet. This is where the unique feature runs, all inside ONE transaction:
     *   1. read the author's follower count
     *   2. DeliveryPolicy chooses PUSH or PULL
     *   3. insert the tweet (the unique key catches a repeated Idempotency-Key)
     *   4. PUSH: copy it to every follower's inbox. PULL: copy nothing.
     * If anything fails the tweet and its copies roll back together, so a follower can never
     * see a tweet that does not exist, and a tweet is never half delivered.
     */
    PostResult postTweet(long authorId, String rawBody, String idempotencyKey) throws SQLException {
        String body = validateBody(rawBody);
        if (idempotencyKey != null && !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw Failure.badRequest("INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be 1-64 characters: letters, digits, . _ : -");
        }
        return db.inTransaction(c -> {
            UserRow author = requireUser(c, authorId);
            Delivery delivery = policy.choose(author.followerCount());

            Optional<TweetRow> inserted = repo.insertTweet(c, authorId, body, delivery, idempotencyKey);
            if (inserted.isEmpty()) {
                return replay(c, authorId, body, idempotencyKey);
            }
            TweetRow tweet = inserted.get();

            // The author always gets a row for their own tweet. That is also how a celebrity
            // sees their own PULL tweets: the read path pulls only from people you follow.
            repo.insertOwnEntry(c, authorId, tweet.id());
            int rows = 1;
            if (delivery == Delivery.PUSH) {
                rows += repo.fanOutToFollowers(c, tweet.id(), authorId);
            }
            repo.recordFanOutRows(c, tweet.id(), rows);

            return new PostResult(tweet.id(), authorId, body, delivery, rows, false, tweet.createdAt());
        });
    }

    /** The same key was already used: return the original tweet instead of creating a second one. */
    private PostResult replay(Connection c, long authorId, String body, String key) throws SQLException {
        TweetRow original = repo.findTweetByKey(c, authorId, key)
                .orElseThrow(() -> new IllegalStateException("idempotency conflict but no row found"));
        if (!original.body().equals(body)) {
            // Same key, different content: the client probably has a bug. Never guess which one it meant.
            throw Failure.conflict("IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used for a different tweet body");
        }
        return new PostResult(original.id(), authorId, original.body(), original.delivery(),
                original.fanOutRows(), true, original.createdAt());
    }

    // ------------------------------------------------------------- timeline

    /**
     * Newest-first home timeline, paged with a cursor. "before" means "only tweets with an id
     * smaller than this", so each page continues exactly where the last one ended, even if new
     * tweets arrive meanwhile. (Page-number paging would shift and show duplicates.)
     */
    TimelinePage timeline(long userId, Long before, Integer limit) throws SQLException {
        int pageSize = limit == null ? DEFAULT_PAGE : limit;
        if (pageSize < 1 || pageSize > MAX_PAGE) {
            throw Failure.badRequest("INVALID_LIMIT", "limit must be between 1 and " + MAX_PAGE);
        }
        long cursor = before == null ? Long.MAX_VALUE : before;
        if (cursor < 1) {
            throw Failure.badRequest("INVALID_CURSOR", "before must be a tweet id (1 or higher)");
        }
        return db.read(c -> {
            requireUser(c, userId);
            // Ask for one extra row. If it exists there is another page; we never show it.
            List<TimelineItem> rows = repo.readTimeline(c, userId, cursor, pageSize + 1);
            boolean hasMore = rows.size() > pageSize;
            List<TimelineItem> page = hasMore ? rows.subList(0, pageSize) : rows;
            Long next = hasMore ? page.get(page.size() - 1).tweetId() : null;
            return new TimelinePage(userId, List.copyOf(page), next);
        });
    }

    // -------------------------------------------------------------- helpers

    private UserRow requireUser(Connection c, long id) throws SQLException {
        return repo.findUser(c, id)
                .orElseThrow(() -> Failure.notFound("USER_NOT_FOUND", "No user with id " + id));
    }

    private static void rejectSelfFollow(long followerId, long followeeId) {
        if (followerId == followeeId) {
            throw Failure.badRequest("SELF_FOLLOW", "You cannot follow yourself");
        }
    }

    private static String validateBody(String raw) {
        String body = raw == null ? "" : raw.strip();
        if (body.isEmpty()) {
            throw Failure.badRequest("EMPTY_TWEET", "A tweet cannot be empty");
        }
        // Count characters people see (code points), not Java's UTF-16 units, so an emoji counts as one.
        if (body.codePointCount(0, body.length()) > MAX_TWEET_CHARS) {
            throw Failure.badRequest("TWEET_TOO_LONG", "A tweet can have at most " + MAX_TWEET_CHARS + " characters");
        }
        return body;
    }

    private UserView view(UserRow u) {
        return new UserView(u.id(), u.handle(), u.displayName(), u.followerCount(),
                policy.isCelebrity(u.followerCount()), policy.threshold());
    }
}
```

**Explained.**
- `db.inTransaction(c -> { … })` is a *lambda*: a small block of code handed to `Db`, which opens a connection, runs the block, then commits (or rolls back if it throws). Everything inside shares connection `c`.
- `Optional<TweetRow> inserted` is Java's way of saying "maybe a row, maybe nothing". Empty here means "the idempotency key was already used".
- `.orElseThrow(() -> Failure…)` means "give me the value, or throw this error".
- `Pattern` / `matcher(...).matches()` are regular expressions used to validate handles and keys.
- `codePointCount` counts what a person sees as characters, so an emoji is 1, not 2.
- The main logic lives in **`postTweet`** (feature), **`replay`** (safe retry), **`follow`/`unfollow`** (counter + inbox cleanup) and **`timeline`** (cursor rule: fetch `limit + 1` rows; the extra row only tells us a next page exists).

---

## 12.5 `TwitterRepository.java` — all the SQL

- **Importance:** the only place that talks SQL. Without it the service cannot read or write anything.
- **Purpose:** one small method per statement. Each takes a `Connection` so the *service* decides which statements share a transaction.
- **Connections:** called only by `TwitterService`; depends on every table and index in `schema.sql`; returns records from `Models`.
- **What to notice:** `fanOutToFollowers` (a single `INSERT … SELECT` with no Java loop) and `readTimeline` (the two-halves merge). The comments there explain why the inbox is cut to one page *before* joining, a lesson from a real query-plan problem I found while testing.

```java
package learning.twitter;

import learning.twitter.Models.Delivery;
import learning.twitter.Models.TimelineItem;
import learning.twitter.Models.TweetRow;
import learning.twitter.Models.UserRow;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * All SQL lives here and nothing else does. Every method takes a Connection so the service
 * decides which statements share a transaction. There are no business rules in this class.
 */
final class TwitterRepository {

    // ---------------------------------------------------------------- users

    /** Empty result means the handle is already taken (case-insensitive). */
    Optional<UserRow> insertUser(Connection c, String handle, String displayName) throws SQLException {
        String sql = """
                INSERT INTO users (handle, display_name) VALUES (?, ?)
                ON CONFLICT DO NOTHING
                RETURNING id, handle, display_name, follower_count
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, handle);
            ps.setString(2, displayName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(user(rs)) : Optional.empty();
            }
        }
    }

    Optional<UserRow> findUser(Connection c, long id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, handle, display_name, follower_count FROM users WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(user(rs)) : Optional.empty();
            }
        }
    }

    // -------------------------------------------------------------- follows

    /** True only if a new row was created. Following someone you already follow returns false. */
    boolean insertFollow(Connection c, long followerId, long followeeId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO follows (follower_id, followee_id) VALUES (?, ?) ON CONFLICT DO NOTHING")) {
            ps.setLong(1, followerId);
            ps.setLong(2, followeeId);
            return ps.executeUpdate() == 1;
        }
    }

    boolean deleteFollow(Connection c, long followerId, long followeeId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM follows WHERE follower_id = ? AND followee_id = ?")) {
            ps.setLong(1, followerId);
            ps.setLong(2, followeeId);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * Atomic in the database: "follower_count = follower_count + 1" cannot lose an update, even
     * when many people follow the same account at once. The cost is that those updates queue up
     * on one row. That row is the hot spot a very popular account would create.
     */
    int adjustFollowerCount(Connection c, long userId, int delta) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE users SET follower_count = follower_count + ? WHERE id = ? RETURNING follower_count")) {
            ps.setInt(1, delta);
            ps.setLong(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** After an unfollow, remove that author's tweets from the former follower's inbox. */
    int deleteInboxEntriesFromAuthor(Connection c, long readerId, long authorId) throws SQLException {
        String sql = """
                DELETE FROM timeline_entries e
                USING tweets t
                WHERE e.user_id = ? AND e.tweet_id = t.id AND t.author_id = ?
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, readerId);
            ps.setLong(2, authorId);
            return ps.executeUpdate();
        }
    }

    // --------------------------------------------------------------- tweets

    /**
     * Empty result means this author already used this idempotency key. The unique index decides,
     * so two requests arriving at the same instant cannot both insert.
     */
    Optional<TweetRow> insertTweet(Connection c, long authorId, String body, Delivery delivery,
                                   String idempotencyKey) throws SQLException {
        String sql = """
                INSERT INTO tweets (author_id, body, delivery, idempotency_key) VALUES (?, ?, ?, ?)
                ON CONFLICT (author_id, idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING
                RETURNING id, author_id, body, delivery, fan_out_rows, created_at
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, authorId);
            ps.setString(2, body);
            ps.setString(3, delivery.name());
            ps.setString(4, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(tweet(rs)) : Optional.empty();
            }
        }
    }

    Optional<TweetRow> findTweetByKey(Connection c, long authorId, String idempotencyKey) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT id, author_id, body, delivery, fan_out_rows, created_at
                FROM tweets WHERE author_id = ? AND idempotency_key = ?
                """)) {
            ps.setLong(1, authorId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(tweet(rs)) : Optional.empty();
            }
        }
    }

    void recordFanOutRows(Connection c, long tweetId, int rows) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE tweets SET fan_out_rows = ? WHERE id = ?")) {
            ps.setInt(1, rows);
            ps.setLong(2, tweetId);
            ps.executeUpdate();
        }
    }

    // ------------------------------------------------------------- timeline

    void insertOwnEntry(Connection c, long authorId, long tweetId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO timeline_entries (user_id, tweet_id) VALUES (?, ?)")) {
            ps.setLong(1, authorId);
            ps.setLong(2, tweetId);
            ps.executeUpdate();
        }
    }

    /**
     * The fan-out itself. ONE statement copies the tweet into every follower's inbox, so there is
     * no Java loop and no round trip per follower. Returns how many followers received it.
     */
    int fanOutToFollowers(Connection c, long tweetId, long authorId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO timeline_entries (user_id, tweet_id)
                SELECT follower_id, ? FROM follows WHERE followee_id = ?
                """)) {
            ps.setLong(1, tweetId);
            ps.setLong(2, authorId);
            return ps.executeUpdate();
        }
    }

    /**
     * The home timeline: the merge of the two delivery paths, newest first.
     *
     *   INBOX  = rows copied into this user's timeline_entries when tweets were posted (PUSH)
     *   PULLED = tweets from followed celebrities, fetched right now (PULL)
     *
     * The two halves can never contain the same tweet, because every tweet has exactly one
     * delivery value. Each half is cut to "limit" rows first (the newest N of the combined list
     * must be among the newest N of one half), so a celebrity with millions of tweets is not scanned.
     */
    List<TimelineItem> readTimeline(Connection c, long userId, long before, int limit) throws SQLException {
        String sql = """
                (
                    -- Cut the inbox to one page of ids FIRST (a backwards walk of the primary key),
                    -- then look up only those few tweets. Written this way on purpose: without the
                    -- inner LIMIT the planner may join all tweets first and only then apply the limit.
                    SELECT t.id, t.author_id, u.handle, t.body, t.delivery, t.created_at, 'INBOX' AS source
                    FROM (
                        SELECT tweet_id FROM timeline_entries
                        WHERE user_id = ? AND tweet_id < ?
                        ORDER BY tweet_id DESC
                        LIMIT ?
                    ) e
                    JOIN tweets t ON t.id = e.tweet_id
                    JOIN users u  ON u.id = t.author_id
                )
                UNION ALL
                (
                    -- Start from the few accounts this user follows, and for EACH one take only its newest
                    -- "limit" celebrity tweets from tweets_pull_idx. The work grows with the number of
                    -- followed celebrities, not with how many celebrity tweets exist in total.
                    SELECT t.id, t.author_id, u.handle, t.body, t.delivery, t.created_at, 'PULLED' AS source
                    FROM follows f
                    CROSS JOIN LATERAL (
                        SELECT p.id, p.author_id, p.body, p.delivery, p.created_at
                        FROM tweets p
                        WHERE p.author_id = f.followee_id AND p.delivery = 'PULL' AND p.id < ?
                        ORDER BY p.id DESC
                        LIMIT ?
                    ) t
                    JOIN users u ON u.id = t.author_id
                    WHERE f.follower_id = ?
                    ORDER BY t.id DESC
                    LIMIT ?
                )
                ORDER BY id DESC
                LIMIT ?
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, userId);
            ps.setLong(2, before);
            ps.setInt(3, limit);
            ps.setLong(4, before);
            ps.setInt(5, limit);
            ps.setLong(6, userId);
            ps.setInt(7, limit);
            ps.setInt(8, limit);
            List<TimelineItem> items = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    items.add(new TimelineItem(
                            rs.getLong("id"), rs.getLong("author_id"), rs.getString("handle"),
                            rs.getString("body"), Delivery.valueOf(rs.getString("delivery")),
                            rs.getString("source"), rs.getTimestamp("created_at").toInstant().toString()));
                }
            }
            return items;
        }
    }

    // ------------------------------------------------------------- mapping

    private static UserRow user(ResultSet rs) throws SQLException {
        return new UserRow(rs.getLong("id"), rs.getString("handle"),
                rs.getString("display_name"), rs.getInt("follower_count"));
    }

    private static TweetRow tweet(ResultSet rs) throws SQLException {
        return new TweetRow(rs.getLong("id"), rs.getLong("author_id"), rs.getString("body"),
                Delivery.valueOf(rs.getString("delivery")), rs.getInt("fan_out_rows"),
                rs.getTimestamp("created_at").toInstant().toString());
    }
}
```

**Explained.**
- `PreparedStatement` with `?` placeholders sends values separately from the SQL text. This prevents **SQL injection**: user text can never become SQL.
- `""" … """` is a Java *text block*, a multi-line string, handy for SQL.
- `try (…) { }` (try-with-resources) closes statements and result sets automatically, even on errors.
- `ON CONFLICT … DO NOTHING` turns "duplicate" into "no row returned" instead of an exception. That is how `insertFollow` and `insertTweet` stay safe under races.
- `RETURNING` gives back the stored row (or new counter value) in the same statement, which saves a second query.
- `CROSS JOIN LATERAL (…)` means "for each followed account, run this small query once". It is what lets each followee contribute only its newest `limit` celebrity tweets.

---

## 12.6 `Db.java` — connections and transactions

- **Importance:** every database call goes through it. Without it nothing could commit or roll back.
- **Purpose:** `read(...)` runs work with auto-commit; `inTransaction(...)` runs work as one all-or-nothing unit and rolls back on any error.
- **Connections:** used by `TwitterService` (both methods) and `Api` (only `/health`). Uses the PostgreSQL JDBC driver.
- **What to notice:** the timeouts (a dead database fails in seconds) and the comment that a new connection per call is a *known* simplification.

```java
package learning.twitter;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/**
 * Opens connections and runs a unit of work either on its own or inside one transaction.
 * Repositories never decide where a transaction starts or ends; the service does,
 * by choosing read(...) or inTransaction(...).
 */
final class Db {

    @FunctionalInterface
    interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    private final String url;
    private final Properties properties = new Properties();

    Db(String url, String user, String password) {
        this.url = url;
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        // A dead database should fail a request in seconds, not hang a thread forever.
        properties.setProperty("connectTimeout", "3");
        properties.setProperty("socketTimeout", "30");
    }

    // A new connection per call is slow at high volume. A connection pool is the obvious next
    // step, but it would hide the transaction boundaries this project wants you to see.
    private Connection open() throws SQLException {
        return DriverManager.getConnection(url, properties);
    }

    /** Plain reads. Each statement commits on its own (auto-commit). */
    <T> T read(Work<T> work) throws SQLException {
        try (Connection connection = open()) {
            return work.run(connection);
        }
    }

    /**
     * Everything the work does commits together, or none of it does.
     * We stay on PostgreSQL's default isolation level (READ COMMITTED). The races in this system
     * are settled by unique keys and atomic "counter = counter + 1" updates, not by a stricter level.
     */
    <T> T inTransaction(Work<T> work) throws SQLException {
        try (Connection connection = open()) {
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            }
        }
    }
}
```

**Explained.** `@FunctionalInterface` marks `Work<T>` as an interface with exactly one method, so a lambda can be used for it. `<T>` is a *generic*: the same helper can return a user, a list, or a count. `DriverManager.getConnection` opens a JDBC connection.

---

## 12.7 `Api.java` — the HTTP layer

- **Importance:** the front door. Without it nothing can call the system.
- **Purpose:** maps URLs to service calls, converts JSON to and from Java records, and converts `Failure` and database errors into clean HTTP responses.
- **Connections:** receives requests from curl/clients; calls `TwitterService`; uses `Models`, `Failure`; `Main` starts it.
- **What to notice:** no business rule is decided here (not even the 280-character limit). Unknown JSON fields are rejected on purpose. `201` vs `200` on a post tells the client whether it was a new tweet or a replay.

```java
package learning.twitter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * The HTTP layer. It does three things only: pick the route, turn JSON into Java objects,
 * and turn results and errors back into JSON. No business rule is decided here.
 *
 * Routes:
 *   GET    /health
 *   POST   /users
 *   GET    /users/{id}
 *   PUT    /users/{id}/following/{otherId}      follow
 *   DELETE /users/{id}/following/{otherId}      unfollow
 *   POST   /users/{id}/tweets                   post (optional Idempotency-Key header)
 *   GET    /users/{id}/timeline?limit=&before=  home timeline
 */
final class Api {

    private static final int MAX_BODY_BYTES = 16 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final TwitterService service;
    private final Db db;
    private HttpServer server;

    Api(TwitterService service, Db db) {
        this.service = service;
        this.db = db;
    }

    /** What a route returns: a status code and a body. */
    private record Reply(int status, Object body) {}

    void start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", this::handle);
        // A small fixed pool: requests wait their turn instead of the JVM running out of threads.
        server.setExecutor(Executors.newFixedThreadPool(16));
        server.start();
    }

    void stop() {
        if (server != null) {
            server.stop(1);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        Reply reply;
        try {
            reply = route(exchange);
        } catch (Failure f) {
            reply = new Reply(f.status, new Models.ErrorBody(f.code, f.getMessage()));
        } catch (SQLException e) {
            // Full detail goes to our log; the caller only sees a safe summary.
            System.err.println("[api] database error: " + e.getMessage());
            Failure f = Failure.fromSql(e);
            reply = new Reply(f.status, new Models.ErrorBody(f.code, f.getMessage()));
        } catch (RuntimeException e) {
            e.printStackTrace();
            reply = new Reply(500, new Models.ErrorBody("INTERNAL_ERROR", "Something went wrong on our side."));
        }
        write(exchange, reply);
    }

    private Reply route(HttpExchange ex) throws IOException, SQLException {
        String method = ex.getRequestMethod();
        // "/users/1/timeline".split("/") gives ["", "users", "1", "timeline"], so real segments start at 1.
        String[] parts = ex.getRequestURI().getRawPath().split("/");
        int n = parts.length - 1;

        if (n == 1 && parts[1].equals("health")) {
            requireMethod(method, "GET");
            db.read(c -> c.createStatement().execute("SELECT 1"));
            return new Reply(200, Map.of("status", "ok"));
        }
        if (n == 1 && parts[1].equals("users")) {
            requireMethod(method, "POST");
            return new Reply(201, service.createUser(readJson(ex, Models.CreateUserRequest.class)));
        }
        if (n >= 2 && parts[1].equals("users")) {
            long userId = parseId(parts[2]);

            if (n == 2) {
                requireMethod(method, "GET");
                return new Reply(200, service.getUser(userId));
            }
            if (n == 4 && parts[3].equals("following")) {
                long otherId = parseId(parts[4]);
                return switch (method) {
                    case "PUT" -> new Reply(200, service.follow(userId, otherId));
                    case "DELETE" -> new Reply(200, service.unfollow(userId, otherId));
                    default -> throw new Failure(405, "METHOD_NOT_ALLOWED", "Use PUT or DELETE for this route");
                };
            }
            if (n == 3 && parts[3].equals("tweets")) {
                requireMethod(method, "POST");
                Models.TweetRequest request = readJson(ex, Models.TweetRequest.class);
                Models.PostResult result = service.postTweet(userId, request.body(),
                        ex.getRequestHeaders().getFirst("Idempotency-Key"));
                // 201 for a new tweet, 200 when an earlier request with the same key is being replayed.
                return new Reply(result.replayed() ? 200 : 201, result);
            }
            if (n == 3 && parts[3].equals("timeline")) {
                requireMethod(method, "GET");
                String query = ex.getRequestURI().getRawQuery();
                return new Reply(200, service.timeline(userId,
                        queryLong(query, "before"), queryInt(query, "limit")));
            }
        }
        throw Failure.notFound("NOT_FOUND", "No such route: " + method + " " + ex.getRequestURI().getPath());
    }

    private static void requireMethod(String actual, String expected) {
        if (!actual.equals(expected)) {
            throw new Failure(405, "METHOD_NOT_ALLOWED", "Use " + expected + " for this route");
        }
    }

    private static long parseId(String text) {
        try {
            long id = Long.parseLong(text);
            if (id < 1) {
                throw new NumberFormatException();
            }
            return id;
        } catch (NumberFormatException e) {
            throw Failure.badRequest("INVALID_ID", "Ids are positive whole numbers; got: " + text);
        }
    }

    // Tiny query-string readers. We only have two parameters, so a parsing library would be overkill.
    private static String queryValue(String query, String name) {
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }

    private static Long queryLong(String query, String name) {
        String v = queryValue(query, name);
        try {
            return v == null ? null : Long.valueOf(v);
        } catch (NumberFormatException e) {
            throw Failure.badRequest("INVALID_" + name.toUpperCase(), name + " must be a whole number");
        }
    }

    private static Integer queryInt(String query, String name) {
        String v = queryValue(query, name);
        try {
            return v == null ? null : Integer.valueOf(v);
        } catch (NumberFormatException e) {
            throw Failure.badRequest("INVALID_" + name.toUpperCase(), name + " must be a whole number");
        }
    }

    private static <T> T readJson(HttpExchange ex, Class<T> type) throws IOException {
        // Read one byte more than the limit so we can tell "exactly at the limit" from "too big".
        byte[] bytes = ex.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new Failure(413, "BODY_TOO_LARGE", "Request body is larger than " + MAX_BODY_BYTES + " bytes");
        }
        if (bytes.length == 0) {
            throw Failure.badRequest("EMPTY_BODY", "Send a JSON body");
        }
        try {
            return JSON.readValue(bytes, type);
        } catch (JsonProcessingException e) {
            // Unknown field names are rejected on purpose: a typo like "bodyy" should be an error, not ignored.
            throw Failure.badRequest("INVALID_JSON", "Could not read the JSON body: " + e.getOriginalMessage());
        }
    }

    private static void write(HttpExchange ex, Reply reply) throws IOException {
        byte[] payload = JSON.writeValueAsBytes(reply.body());
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(reply.status(), payload.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(payload);
        }
    }
}
```

**Explained.** `HttpServer` is the small web server built into the JDK. `ObjectMapper` is Jackson's JSON converter. `Executors.newFixedThreadPool(16)` handles up to 16 requests at once; more wait their turn. The `switch (method) { case "PUT" -> …; case "DELETE" -> …; default -> … }` is a modern *switch expression* that returns a value. The main logic is in `route` (URL matching) and `handle` (the three `catch` blocks that turn errors into responses).

---

## 12.8 `Failure.java`

- **Importance:** gives errors a status code and a code name so the API can answer precisely. Without it every error would be a generic 500.
- **Purpose:** an exception that carries `status` and `code`; also maps database connection errors to `503`.
- **Connections:** thrown by `TwitterService`; caught by `Api`.
- **What to notice:** `fromSql` hides SQL details from callers.

```java
package learning.twitter;

import java.sql.SQLException;

/**
 * An error we want to show the caller as a clean JSON response.
 * Business rules throw this; Api.java turns it into an HTTP status and body.
 */
final class Failure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    final int status;
    final String code;

    Failure(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static Failure badRequest(String code, String message) {
        return new Failure(400, code, message);
    }

    static Failure notFound(String code, String message) {
        return new Failure(404, code, message);
    }

    static Failure conflict(String code, String message) {
        return new Failure(409, code, message);
    }

    /**
     * Connection problems (SQLState class 08) and "server is shutting down" (57P01) mean
     * "try again later", so they become 503. Everything else is our bug and becomes 500.
     * Either way the caller never sees SQL text or stack traces.
     */
    static Failure fromSql(SQLException e) {
        String state = e.getSQLState();
        boolean unavailable = state != null && (state.startsWith("08") || state.equals("57P01"));
        if (unavailable) {
            return new Failure(503, "DATABASE_UNAVAILABLE", "The database is not reachable right now. Try again shortly.");
        }
        return new Failure(500, "INTERNAL_ERROR", "Something went wrong on our side.");
    }
}
```

---

## 12.9 `Models.java`

- **Importance:** the shapes of data that cross layer boundaries. Without it the code would pass loose maps around.
- **Purpose:** Java `record`s for request bodies, database rows and responses, plus the `Delivery` enum.
- **Connections:** used by every other class; Jackson turns the records into JSON and back.
- **What to notice:** `TimelineItem.source` (`INBOX` or `PULLED`) and `PostResult.timelineRowsWritten` exist only to make the feature **visible**.

```java
package learning.twitter;

import java.util.List;

/** Plain data carriers: request bodies, response bodies, and rows read from the database. */
final class Models {

    private Models() {}

    /** How a tweet reaches readers. Decided once per tweet, by DeliveryPolicy, and stored in tweets.delivery. */
    enum Delivery { PUSH, PULL }

    // ---- request bodies (Jackson fills these from JSON) ----
    record CreateUserRequest(String handle, String displayName) {}

    record TweetRequest(String body) {}

    // ---- rows as the repository reads them ----
    record UserRow(long id, String handle, String displayName, int followerCount) {}

    record TweetRow(long id, long authorId, String body, Delivery delivery, int fanOutRows, String createdAt) {}

    // ---- response bodies ----
    record UserView(long id, String handle, String displayName, int followerCount,
                    boolean celebrity, int celebrityThreshold) {}

    record PostResult(long tweetId, long authorId, String body, Delivery delivery,
                      int timelineRowsWritten, boolean replayed, String createdAt) {}

    record FollowResult(long followerId, long followeeId, boolean following, boolean changed,
                        int followeeFollowerCount) {}

    /** source is INBOX (copied at post time) or PULLED (fetched from a celebrity at read time). */
    record TimelineItem(long tweetId, long authorId, String authorHandle, String body,
                        Delivery delivery, String source, String createdAt) {}

    /** nextBefore is null on the last page; otherwise send it back as ?before= to get older tweets. */
    record TimelinePage(long userId, List<TimelineItem> items, Long nextBefore) {}

    record ErrorBody(String error, String message) {}
}
```

**Explained.** A `record` is a compact immutable class: `record UserRow(long id, String handle, …)` automatically gets a constructor, getters (`id()`), `equals` and `toString`. An `enum` is a fixed list of allowed values.

---

## 12.10 `Main.java`

- **Importance:** the entry point. Without it the jar has nothing to run.
- **Purpose:** reads environment variables, builds the objects, starts the server.
- **Connections:** creates `Db`, `DeliveryPolicy`, `TwitterRepository`, `TwitterService`, `Api`. Settings arrive from `compose.yaml`.
- **What to notice:** the default threshold in code is 100,000 and the demo overrides it to 3 in `compose.yaml`.

```java
package learning.twitter;

/**
 * Wires the pieces together and starts them. No logic of its own.
 * All settings come from environment variables so Docker Compose can change them without a rebuild.
 */
public final class Main {

    private Main() {}

    public static void main(String[] args) throws Exception {
        Db db = new Db(
                env("DB_URL", "jdbc:postgresql://localhost:5432/twitter"),
                env("DB_USER", "twitter"),
                env("DB_PASSWORD", "learning-only"));

        // Real services use a threshold in the hundreds of thousands. The demo uses 3 so you can
        // reach "celebrity" with three follows instead of three hundred thousand.
        DeliveryPolicy policy = new DeliveryPolicy(Integer.parseInt(env("CELEBRITY_THRESHOLD", "100000")));
        TwitterService service = new TwitterService(db, new TwitterRepository(), policy);
        Api api = new Api(service, db);

        int port = Integer.parseInt(env("PORT", "8080"));
        api.start(port);
        Runtime.getRuntime().addShutdownHook(new Thread(api::stop));
        System.out.println("Twitter demo listening on port " + port
                + " (celebrity threshold = " + policy.threshold() + " followers)");
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
```

---

## 12.11 `pom.xml`

- **Importance:** without it Maven cannot compile or package the project, and the Docker build stops.
- **Purpose:** sets Java 17, adds the PostgreSQL driver and Jackson, and builds one runnable "fat" jar.
- **Connections:** used by the `Dockerfile` build stage; its manifest points at `learning.twitter.Main`.
- **What to notice:** only two libraries. `ServicesResourceTransformer` keeps the driver's service file so `DriverManager` can find PostgreSQL inside the fat jar. *Note: the pom pins the same library versions the code was compiled and run with (`javac`, JDK 21, `--release 17`). GitHub Actions runs the Maven build inside the Docker image build.*

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>

  <groupId>learning</groupId>
  <artifactId>twitter</artifactId>
  <version>1.0.0</version>

  <properties>
    <maven.compiler.release>17</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>

  <dependencies>
    <!-- PostgreSQL JDBC driver. The HTTP server comes from the JDK itself. -->
    <dependency>
      <groupId>org.postgresql</groupId>
      <artifactId>postgresql</artifactId>
      <version>42.7.15</version>
    </dependency>
    <!-- Reads and writes JSON. Used only in Api.java. Java records need Jackson 2.12 or newer. -->
    <dependency>
      <groupId>com.fasterxml.jackson.core</groupId>
      <artifactId>jackson-databind</artifactId>
      <version>2.23.0</version>
    </dependency>
  </dependencies>

  <build>
    <finalName>twitter</finalName>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-compiler-plugin</artifactId>
        <version>3.13.0</version>
      </plugin>
      <plugin>
        <!-- Builds one runnable jar that contains the driver and Jackson. -->
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-shade-plugin</artifactId>
        <version>3.6.0</version>
        <executions>
          <execution>
            <phase>package</phase>
            <goals><goal>shade</goal></goals>
            <configuration>
              <createDependencyReducedPom>false</createDependencyReducedPom>
              <transformers>
                <transformer implementation="org.apache.maven.plugins.shade.resource.ManifestResourceTransformer">
                  <mainClass>learning.twitter.Main</mainClass>
                </transformer>
                <!-- Keeps the driver's service file so DriverManager can find PostgreSQL inside the fat jar. -->
                <transformer implementation="org.apache.maven.plugins.shade.resource.ServicesResourceTransformer"/>
              </transformers>
              <filters>
                <filter>
                  <artifact>*:*</artifact>
                  <excludes>
                    <!-- Signature files from signed dependencies make a merged jar fail to start. -->
                    <exclude>META-INF/*.SF</exclude>
                    <exclude>META-INF/*.DSA</exclude>
                    <exclude>META-INF/*.RSA</exclude>
                  </excludes>
                </filter>
              </filters>
            </configuration>
          </execution>
        </executions>
      </plugin>
    </plugins>
  </build>
</project>
```

---

## 12.12 `Dockerfile`

- **Importance:** it is how the Java app becomes a container.
- **Purpose:** stage 1 builds the jar with Maven; stage 2 copies only the jar into a small Java runtime image and runs it as a non-root user.
- **Connections:** built by `compose.yaml` (`build: .`), uses `pom.xml` and `src/`.
- **What to notice:** two stages keep Maven and the source code out of the final image.

```dockerfile
# Stage 1: compile and build one runnable jar.
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml .
COPY src src
RUN mvn -B -q package

# Stage 2: only a Java runtime and the jar. No Maven, no source code.
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /build/target/twitter.jar /app/twitter.jar
# Do not run as root inside the container.
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/twitter.jar"]
```

---

## 12.13 `compose.yaml`

- **Importance:** starts the whole system with one command. Without it you would start PostgreSQL and the app by hand.
- **Purpose:** defines the `db` and `app` containers, passes settings (including `CELEBRITY_THRESHOLD: "3"`), and makes the app wait until PostgreSQL is healthy.
- **Connections:** mounts `db/schema.sql` into PostgreSQL; builds the app from the `Dockerfile`.
- **What to notice:** ports are bound to `127.0.0.1` only (the demo has no login). The host port for PostgreSQL is **5433** so it does not clash with a local PostgreSQL.

```yaml
# Two containers:
#   db   PostgreSQL: users, follows, tweets, timeline_entries
#   app  the Java API (hybrid fan-out lives here and in the SQL it runs)

services:
  db:
    image: postgres:17-alpine
    environment:
      POSTGRES_DB: twitter
      POSTGRES_USER: twitter
      POSTGRES_PASSWORD: learning-only
    volumes:
      # Named volume: data survives "docker compose down", but not "docker compose down -v".
      - twitter-data:/var/lib/postgresql/data
      # Scripts in this folder run once, when the data volume is empty.
      - ./db/schema.sql:/docker-entrypoint-initdb.d/001-schema.sql:ro
    ports:
      # Only for you: lets psql on your computer reach the database.
      # Port 5433 (not 5432) so it does not clash with a PostgreSQL you may already have installed.
      - "127.0.0.1:5433:5432"
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U twitter -d twitter"]
      interval: 2s
      timeout: 3s
      retries: 30

  app:
    build: .
    image: twitter-learning:local
    restart: unless-stopped
    environment:
      DB_URL: jdbc:postgresql://db:5432/twitter
      DB_USER: twitter
      DB_PASSWORD: learning-only
      PORT: "8080"
      # Demo value. An account with 3 or more followers counts as a celebrity.
      CELEBRITY_THRESHOLD: "3"
    ports:
      # Bound to this computer only. The demo has no login, so it must not be reachable from outside.
      - "127.0.0.1:8080:8080"
    depends_on:
      db:
        condition: service_healthy

volumes:
  twitter-data:
```

---

## 12.14 `.dockerignore`, `.gitignore` and `.gitattributes`

- **Importance:** low. They keep build output, IDE files and docs out of the Docker build context and out of Git.
- **Purpose / Connections:** used by `docker build` and `git`.
- **What to notice:** nothing secret is stored in the project. The database password in `compose.yaml` is a demo value (`learning-only`), which is fine for a local demo and wrong for anything real.

```text
target
.git
.idea
*.iml
*.md
scripts
```

```text
target/
.idea/
*.iml
.vscode/
```

`.gitattributes` keeps `demo.sh` on LF line endings, so it still runs after a Windows checkout:

```text
# Shell scripts must keep LF line endings, or bash fails on them after a Windows checkout.
* text=auto
*.sh text eol=lf
```

---

## 12.15 `scripts/demo.sh`

- **Importance:** medium. It is the runnable proof of the design: the same requests I use in Part 13, in one script, including the two race tests.
- **Purpose:** walks through users, push, pull, paging, safe retry, invalid input, unfollow and two concurrent tests.
- **Connections:** calls the API on `http://localhost:8080` (override with `BASE=…`). Needs only `bash` and `curl`.
- **What to notice:** it assumes **fresh data** (user ids start at 1). Run `docker compose down -v` first if you ran it before. The race tests use `&` (background jobs) and `wait` to send requests at the same instant.

```bash
#!/usr/bin/env bash
# Walks through the whole design with real requests. Run it ONCE against a fresh database
# (docker compose down -v && docker compose up --build -d), because it assumes user ids start at 1.
# Needs only bash and curl. Works in Git Bash, WSL, macOS and Linux.

BASE="${BASE:-http://localhost:8080}"

# req METHOD PATH [JSON_BODY] [EXTRA_HEADER]  -> prints the request, then "HTTP <status>" and the body
req() {
  local method="$1" path="$2" body="${3:-}" header="${4:-}"
  local args=(-s -w '\nHTTP %{http_code}\n' -X "$method" "$BASE$path")
  [ -n "$body" ] && args+=(-H 'Content-Type: application/json' -d "$body")
  [ -n "$header" ] && args+=(-H "$header")
  echo "\$ $method $path ${body:+$body }${header:+[$header]}"
  curl "${args[@]}"
  echo
}

step() { echo; echo "=== $* ==="; }

step "1. Create five users (ids 1-5: ada, bob, carol, dave, eve)"
for pair in ada:Ada bob:Bob carol:Carol dave:Dave eve:Eve; do
  req POST /users "{\"handle\":\"${pair%%:*}\",\"displayName\":\"${pair##*:}\"}"
done

step "2. NORMAL FLOW: bob follows eve, eve tweets. Eve has 1 follower, below the threshold of 3 -> PUSH"
req PUT /users/2/following/5
req POST /users/5/tweets '{"body":"Hello from eve"}'

step "3. ada tweets while she has 2 followers (bob, carol) -> still PUSH"
req PUT /users/2/following/1
req PUT /users/3/following/1
req POST /users/1/tweets '{"body":"ada tweet 1 (before she is a celebrity)"}'

step "4. dave follows ada. She now has 3 followers -> celebrity"
req PUT /users/4/following/1
req GET /users/1

step "5. UNIQUE FEATURE: ada tweets again -> PULL, only her own row is written"
req POST /users/1/tweets '{"body":"ada tweet 2 (celebrity, not copied to followers)"}'

step "6. Timelines. Bob sees both paths merged. Dave never got tweet 1 (he followed later; no backfill)"
req GET /users/2/timeline
req GET /users/4/timeline
req GET /users/1/timeline

step "7. Cursor paging: two items, then continue with ?before=<nextBefore>"
req GET "/users/2/timeline?limit=2"
req GET "/users/2/timeline?limit=2&before=2"

step "8. Idempotent post: same Idempotency-Key twice = one tweet; same key + different body = 409"
req POST /users/5/tweets '{"body":"Posted once"}' 'Idempotency-Key: eve-post-001'
req POST /users/5/tweets '{"body":"Posted once"}' 'Idempotency-Key: eve-post-001'
req POST /users/5/tweets '{"body":"Something else"}' 'Idempotency-Key: eve-post-001'

step "9. Invalid requests"
req POST /users/5/tweets "{\"body\":\"$(printf 'x%.0s' {1..281})\"}"
req POST /users/5/tweets '{"body":"   "}'
req PUT /users/5/following/5
req PUT /users/5/following/999
req POST /users/5/tweets '{"bodyy":"typo in the field name"}'

step "10. Unfollow: bob unfollows ada. Her PUSH tweet is deleted from his inbox, her PULL tweet stops being fetched"
req DELETE /users/2/following/1
req GET /users/2/timeline

step "11. RACE A: 8 identical posts at the same instant with the same Idempotency-Key"
for i in 1 2 3 4 5 6 7 8; do
  curl -s -o /dev/null -w 'HTTP %{http_code}\n' -X POST "$BASE/users/5/tweets" \
    -H 'Content-Type: application/json' -H 'Idempotency-Key: race-key-1' \
    -d '{"body":"Sent 8 times, stored once"}' &
done | sort | uniq -c
wait
echo "Tweets with that body in eve's timeline (must be 1):"
curl -s "$BASE/users/5/timeline?limit=50" | grep -o 'Sent 8 times, stored once' | wc -l

step "12. RACE B: 10 new users follow ada at the same instant. followerCount must rise by exactly 10 (no lost updates)"
echo "before:"; curl -s "$BASE/users/1"; echo
ids=()
for i in 1 2 3 4 5 6 7 8 9 10; do
  id=$(curl -s -X POST "$BASE/users" -H 'Content-Type: application/json' \
        -d "{\"handle\":\"fan$i\",\"displayName\":\"Fan $i\"}" | sed -E 's/.*"id":([0-9]+).*/\1/')
  ids+=("$id")
done
for id in "${ids[@]}"; do curl -s -o /dev/null -X PUT "$BASE/users/$id/following/1" & done
wait
echo "after (expect followerCount = before + 10):"; curl -s "$BASE/users/1"; echo
```

---

## 12.16 `scripts/verify.sh`

- **Importance:** high. `demo.sh` only prints results; this script fails when a result is wrong, so a broken change cannot go unnoticed.
- **Purpose:** 31 end-to-end checks: PUSH and PULL, the merged timeline, paging, safe retry, invalid input, crossing the threshold in both directions, unfollow, and both races.
- **Connections:** calls the API with `curl` and checks a few rows directly in PostgreSQL through `docker compose exec`. Run by `.github/workflows/test.yml`.
- **What to notice:** it needs a fresh database and stops if the `users` table is not empty. Set `CELEBRITY_THRESHOLD` to 1000 and five checks fail, which proves the test really covers the unique feature.

```bash
#!/usr/bin/env bash
# Pass/fail end-to-end test. demo.sh shows you the behaviour; this script checks it and exits 1
# if anything is wrong, so GitHub Actions can run it on every push.
# Needs a FRESH database (docker compose down -v && docker compose up --build -d).

BASE="${BASE:-http://localhost:8080}"
# How to reach psql. The default uses the db container, so nothing extra needs installing.
PSQL="${PSQL:-docker compose exec -T db psql -U twitter -d twitter}"
passed=0; failed=0

# call METHOD PATH [BODY] [HEADER] -> sets $status and $body
call() {
  local args=(-s -w '\n%{http_code}' -X "$1" "$BASE$2")
  [ -n "${3:-}" ] && args+=(-H 'Content-Type: application/json' -d "$3")
  [ -n "${4:-}" ] && args+=(-H "$4")
  local out; out=$(curl "${args[@]}")
  status="${out##*$'\n'}"; body="${out%$'\n'*}"
}
check() { # check NAME EXPECTED ACTUAL
  if [ "$2" = "$3" ]; then passed=$((passed+1)); echo "PASS  $1"
  else failed=$((failed+1)); echo "FAIL  $1"; echo "      expected: $2"; echo "      actual:   $3"; fi
}
field()  { printf '%s' "$body" | grep -oE "\"$1\":(\"[^\"]*\"|[^,}]*)" | head -1 | cut -d: -f2- | tr -d '"'; }
items()  { printf '%s' "$body" | grep -oE '"tweetId":[0-9]+' | cut -d: -f2 | tr '\n' ' ' | sed 's/ $//'; }
source_() { printf '%s' "$body" | grep -oE '"source":"[A-Z]+"' | cut -d'"' -f4 | tr '\n' ' ' | sed 's/ $//'; }
sql()    { $PSQL -At -c "$1" </dev/null | tr -d '\r'; }

[ "$(sql 'SELECT count(*) FROM users')" = "0" ] || { echo "Database is not empty (or not reachable). Start fresh: docker compose down -v"; exit 1; }

# --- users and follows (ids: ada 1, bob 2, carol 3, dave 4, eve 5)
for h in ada bob carol dave eve; do call POST /users "{\"handle\":\"$h\",\"displayName\":\"$h\"}"; done
check "fifth user gets id 5" "201 5" "$status $(field id)"
call POST /users '{"handle":"ADA","displayName":"x"}';  check "handles are case-insensitive" "409 HANDLE_TAKEN" "$status $(field error)"
call PUT /users/2/following/5;  check "follow counts once" "true 1" "$(field changed) $(field followeeFollowerCount)"
call PUT /users/2/following/5;  check "repeated follow changes nothing" "false 1" "$(field changed) $(field followeeFollowerCount)"

# --- the unique feature: PUSH below the threshold, PULL at or above it
call POST /users/5/tweets '{"body":"eve 1"}';  check "normal author is PUSH, follower + own row" "201 PUSH 2" "$status $(field delivery) $(field timelineRowsWritten)"
call PUT /users/2/following/1; call PUT /users/3/following/1
call POST /users/1/tweets '{"body":"ada 1"}';  check "2 followers is still PUSH" "PUSH 3" "$(field delivery) $(field timelineRowsWritten)"
call PUT /users/4/following/1
call GET /users/1;                             check "3 followers makes a celebrity" "3 true" "$(field followerCount) $(field celebrity)"
call POST /users/1/tweets '{"body":"ada 2"}';  check "celebrity is PULL, one row written" "PULL 1" "$(field delivery) $(field timelineRowsWritten)"
check "celebrity tweet is in nobody else's inbox" "1" "$(sql 'SELECT string_agg(user_id::text, chr(44)) FROM timeline_entries WHERE tweet_id = 3')"

call GET /users/2/timeline;  check "follower sees both paths merged, newest first" "3 2 1 / PULLED INBOX INBOX" "$(items) / $(source_)"
call GET /users/4/timeline;  check "late follower gets the PULL tweet, no backfill" "3" "$(items)"
call GET /users/1/timeline;  check "author sees own tweets once" "3 2" "$(items)"
call GET '/users/2/timeline?limit=2';           check "page 1 and its cursor" "3 2 / 2" "$(items) / $(field nextBefore)"
call GET '/users/2/timeline?limit=2&before=2';  check "page 2 continues exactly there" "1 / null" "$(items) / $(field nextBefore)"

# --- safe retry
call POST /users/5/tweets '{"body":"once"}' 'Idempotency-Key: k1';   first=$(field tweetId); check "first post with a key" "201 false" "$status $(field replayed)"
call POST /users/5/tweets '{"body":"once"}' 'Idempotency-Key: k1';   check "retry returns the same tweet" "200 true $first" "$status $(field replayed) $(field tweetId)"
call POST /users/5/tweets '{"body":"other"}' 'Idempotency-Key: k1';  check "same key, other text is refused" "409 IDEMPOTENCY_KEY_REUSED" "$status $(field error)"

# --- invalid input
call POST /users/5/tweets "{\"body\":\"$(printf 'x%.0s' {1..280})\"}";  check "280 characters is allowed" "201" "$status"
call POST /users/5/tweets "{\"body\":\"$(printf 'x%.0s' {1..281})\"}";  check "281 characters is refused" "400 TWEET_TOO_LONG" "$status $(field error)"
call POST /users/5/tweets '{"body":"   "}';    check "blank tweet is refused" "400 EMPTY_TWEET" "$status $(field error)"
call POST /users/5/tweets '{"bodyy":"typo"}';  check "unknown JSON field is refused" "400 INVALID_JSON" "$status $(field error)"
call PUT /users/5/following/5;                 check "self-follow is refused" "400 SELF_FOLLOW" "$status $(field error)"
call PUT /users/5/following/999;               check "unknown user" "404 USER_NOT_FOUND" "$status $(field error)"
call GET '/users/5/timeline?limit=0';          check "limit is validated" "400 INVALID_LIMIT" "$status $(field error)"

# --- dropping back below the threshold, then unfollow
call DELETE /users/4/following/1
call POST /users/1/tweets '{"body":"ada 3"}';  back=$(field tweetId); check "back to 2 followers is PUSH again" "PUSH 3" "$(field delivery) $(field timelineRowsWritten)"
call GET /users/3/timeline;  check "PUSH, PULL, PUSH each appear once, in order" "$back 3 2 / INBOX PULLED INBOX" "$(items) / $(source_)"
call DELETE /users/2/following/1
call GET /users/2/timeline;  check "unfollow removes both kinds of tweet" "0" "$(printf '%s' "$body" | grep -c '"authorId":1,')"

# --- races: the requests run in parallel on purpose
codes=$(for i in 1 2 3 4 5 6 7 8; do
  curl -s -o /dev/null -w '%{http_code}\n' -X POST "$BASE/users/5/tweets" -H 'Content-Type: application/json' \
    -H 'Idempotency-Key: race' -d '{"body":"race"}' & done; wait)
check "8 identical posts at once: one 201, seven 200" "1 7" "$(echo "$codes" | grep -c 201) $(echo "$codes" | grep -c 200)"
check "8 identical posts at once: one row" "1" "$(sql "SELECT count(*) FROM tweets WHERE body = 'race'")"

before=$(sql 'SELECT follower_count FROM users WHERE id = 1'); ids=()
for i in 1 2 3 4 5 6 7 8 9 10; do call POST /users "{\"handle\":\"fan$i\",\"displayName\":\"fan$i\"}"; ids+=("$(field id)"); done
for id in "${ids[@]}"; do curl -s -o /dev/null -X PUT "$BASE/users/$id/following/1" & done; wait
check "10 follows at once add exactly 10" "$((before+10))" "$(sql 'SELECT follower_count FROM users WHERE id = 1')"
check "every follower_count matches the follows table" "0" "$(sql 'SELECT count(*) FROM users u WHERE follower_count <> (SELECT count(*) FROM follows f WHERE f.followee_id = u.id)')"

echo; echo "$passed passed, $failed failed"
[ "$failed" -eq 0 ]
```

---

## 12.17 `.github/workflows/test.yml`

- **Importance:** medium. The app runs without it, but you would have to remember to run the tests yourself.
- **Purpose:** on every push, builds the Docker image, starts both containers, runs `verify.sh`, checks the database-down behavior, then runs `demo.sh` on a fresh database.
- **Connections:** uses `compose.yaml`, `Dockerfile`, `scripts/verify.sh` and `scripts/demo.sh`.
- **What to notice:** the container logs are printed only if a step fails.

```yaml
name: tests

on:
  push:
    branches: [main]
  pull_request:
  workflow_dispatch:

permissions:
  contents: read

jobs:
  end-to-end:
    runs-on: ubuntu-latest
    timeout-minutes: 15
    steps:
      - uses: actions/checkout@v5

      - name: Build the image and start the app with PostgreSQL
        run: docker compose up --build -d

      - name: Wait until the app answers
        run: curl -s --retry 30 --retry-delay 2 --retry-all-errors --fail http://localhost:8080/health

      - name: Run the end-to-end checks
        run: bash scripts/verify.sh

      - name: Database down gives 503, then the app recovers
        run: |
          docker compose stop db
          code=$(curl -s -o /dev/null -w '%{http_code}' http://localhost:8080/users/1/timeline)
          echo "while the database is down: $code"
          test "$code" = 503
          docker compose start db
          curl -s --retry 30 --retry-delay 2 --retry-all-errors --fail http://localhost:8080/health

      - name: The walkthrough script also runs on a fresh database
        run: |
          docker compose down -v
          docker compose up -d
          curl -s --retry 30 --retry-delay 2 --retry-all-errors --fail http://localhost:8080/health
          bash scripts/demo.sh

      - name: Show container logs if something failed
        if: failure()
        run: docker compose logs --no-color
```

---

# PART 13 — Run, verify and explore

> **Note:** the responses below are copied from a real run of this code (JDK 21 + PostgreSQL 16, outside Docker). The Docker build and startup are tested by GitHub Actions; their output is described here, not pasted. Your `createdAt` values will differ.

You need: **Docker Desktop** (or Docker Engine + Compose v2) and **curl**. On Windows, run the commands in **Git Bash** or **WSL** (the PowerShell alternative is at the end).

## 13.1 Prepare

```bash
cd twitter
docker --version
docker compose version
```
Both should print a version. If port 8080 or 5433 is already in use, stop that program or change the left-hand port numbers in `compose.yaml`.

## 13.2 Build and start the app and PostgreSQL

```bash
docker compose down -v          # start from a clean database (safe: demo data only)
docker compose up --build -d
```
- `down -v` removes old containers **and** the named volume, so the demo's user ids start at 1.
- `up --build -d` builds the Java image (first time: a few minutes while Maven downloads libraries), starts PostgreSQL, waits until it is healthy, runs `db/schema.sql`, then starts the app. `-d` runs in the background.

## 13.3 Check that both are running

```bash
docker compose ps
curl -s localhost:8080/health
docker compose logs app | tail -3
```
Expected: both services `running` (the db `healthy`); `{"status":"ok"}`; and a log line:
```text
Twitter demo listening on port 8080 (celebrity threshold = 3 followers)
```

## 13.4 A normal successful request (PUSH)

```bash
curl -s -X POST localhost:8080/users -H 'Content-Type: application/json' -d '{"handle":"ada","displayName":"Ada"}'
curl -s -X POST localhost:8080/users -H 'Content-Type: application/json' -d '{"handle":"bob","displayName":"Bob"}'
curl -s -X POST localhost:8080/users -H 'Content-Type: application/json' -d '{"handle":"carol","displayName":"Carol"}'
curl -s -X POST localhost:8080/users -H 'Content-Type: application/json' -d '{"handle":"dave","displayName":"Dave"}'
curl -s -X POST localhost:8080/users -H 'Content-Type: application/json' -d '{"handle":"eve","displayName":"Eve"}'
```
First one returns (`201`):
```json
{"id":1,"handle":"ada","displayName":"Ada","followerCount":0,"celebrity":false,"celebrityThreshold":3}
```
Ids are 1–5 (ada, bob, carol, dave, eve). Now Bob follows Eve and Eve tweets:

```bash
curl -s -X PUT  localhost:8080/users/2/following/5
curl -s -X POST localhost:8080/users/5/tweets -H 'Content-Type: application/json' -d '{"body":"Hello from eve"}'
```
```json
{"followerId":2,"followeeId":5,"following":true,"changed":true,"followeeFollowerCount":1}
{"tweetId":1,"authorId":5,"body":"Hello from eve","delivery":"PUSH","timelineRowsWritten":2,"replayed":false,"createdAt":"2026-12-14T12:07:38.225551Z"}
```
Eve has 1 follower (< 3), so the tweet was **pushed**: 2 timeline rows (Bob and Eve).

## 13.5 Exercise the unique feature

Make Ada famous (3 followers) and compare her tweets before and after:

```bash
curl -s -X PUT localhost:8080/users/2/following/1
curl -s -X PUT localhost:8080/users/3/following/1
curl -s -X POST localhost:8080/users/1/tweets -H 'Content-Type: application/json' -d '{"body":"ada tweet 1 (before she is a celebrity)"}'
curl -s -X PUT localhost:8080/users/4/following/1
curl -s localhost:8080/users/1
curl -s -X POST localhost:8080/users/1/tweets -H 'Content-Type: application/json' -d '{"body":"ada tweet 2 (celebrity, not copied to followers)"}'
```
```json
{"tweetId":2,"authorId":1,...,"delivery":"PUSH","timelineRowsWritten":3,"replayed":false,...}
{"id":1,"handle":"ada","displayName":"Ada","followerCount":3,"celebrity":true,"celebrityThreshold":3}
{"tweetId":3,"authorId":1,...,"delivery":"PULL","timelineRowsWritten":1,"replayed":false,...}
```
**Look at `timelineRowsWritten`: 3 for the push, 1 for the celebrity tweet.** Now read Bob's and Dave's timelines:

```bash
curl -s localhost:8080/users/2/timeline
curl -s localhost:8080/users/4/timeline
```
Bob (shortened):
```json
{"userId":2,"items":[
 {"tweetId":3,"authorHandle":"ada","body":"ada tweet 2 (celebrity, not copied to followers)","delivery":"PULL","source":"PULLED",...},
 {"tweetId":2,"authorHandle":"ada","body":"ada tweet 1 (before she is a celebrity)","delivery":"PUSH","source":"INBOX",...},
 {"tweetId":1,"authorHandle":"eve","body":"Hello from eve","delivery":"PUSH","source":"INBOX",...}],
 "nextBefore":null}
```
Dave followed Ada late (after tweet 2), so he sees **only tweet 3** (`PULLED`). That demonstrates both the pull path and the no-backfill limitation.

Page through it with a cursor:
```bash
curl -s "localhost:8080/users/2/timeline?limit=2"             # ...,"nextBefore":2
curl -s "localhost:8080/users/2/timeline?limit=2&before=2"    # the last item, "nextBefore":null
```

## 13.6 Reproduce important edge cases and failures

**Safe retry, same key twice, then same key with a different body:**
```bash
curl -s -w ' HTTP %{http_code}\n' -X POST localhost:8080/users/5/tweets -H 'Content-Type: application/json' -H 'Idempotency-Key: eve-post-001' -d '{"body":"Posted once"}'
curl -s -w ' HTTP %{http_code}\n' -X POST localhost:8080/users/5/tweets -H 'Content-Type: application/json' -H 'Idempotency-Key: eve-post-001' -d '{"body":"Posted once"}'
curl -s -w ' HTTP %{http_code}\n' -X POST localhost:8080/users/5/tweets -H 'Content-Type: application/json' -H 'Idempotency-Key: eve-post-001' -d '{"body":"Something else"}'
```
```text
{"tweetId":4,...,"replayed":false,...} HTTP 201
{"tweetId":4,...,"replayed":true,...} HTTP 200        <- same tweet id, not a new tweet
{"error":"IDEMPOTENCY_KEY_REUSED","message":"This Idempotency-Key was already used for a different tweet body"} HTTP 409
```

**Invalid requests:**
```bash
curl -s -w ' HTTP %{http_code}\n' -X PUT localhost:8080/users/5/following/5
curl -s -w ' HTTP %{http_code}\n' -X PUT localhost:8080/users/5/following/999
curl -s -w ' HTTP %{http_code}\n' -X POST localhost:8080/users/5/tweets -H 'Content-Type: application/json' -d '{"bodyy":"typo"}'
```
```text
{"error":"SELF_FOLLOW","message":"You cannot follow yourself"} HTTP 400
{"error":"USER_NOT_FOUND","message":"No user with id 999"} HTTP 404
{"error":"INVALID_JSON","message":"Could not read the JSON body: Unrecognized field \"bodyy\" (class learning.twitter.Models$TweetRequest), not marked as ignorable"} HTTP 400
```

**Unfollow:** `curl -s -X DELETE localhost:8080/users/2/following/1` then read Bob's timeline again. Both of Ada's tweets are gone (the PUSH one deleted from his inbox, the PULL one no longer matched).

**Race A: 8 identical posts at the same instant** (a retry storm):
```bash
for i in 1 2 3 4 5 6 7 8; do
  curl -s -o /dev/null -w 'HTTP %{http_code}\n' -X POST localhost:8080/users/5/tweets \
    -H 'Content-Type: application/json' -H 'Idempotency-Key: race-key-1' \
    -d '{"body":"Sent 8 times, stored once"}' &
done | sort | uniq -c; wait
```
```text
      7 HTTP 200
      1 HTTP 201
```
**Race B: 10 users follow Ada at once.** Before it Ada had 2 followers (Bob left); afterward exactly 12:
```text
before: {"id":1,...,"followerCount":2,"celebrity":false,...}
after:  {"id":1,...,"followerCount":12,"celebrity":true,...}
```
The one-command version of everything above is `./scripts/demo.sh` (run on a fresh database). To *check* the results instead of reading them, run `bash scripts/verify.sh` on a fresh database; it should end with `31 passed, 0 failed`.

**Database down (not in the script; I tested it by stopping PostgreSQL):**
```bash
docker compose stop db
curl -s -w ' HTTP %{http_code}\n' localhost:8080/users/1/timeline
docker compose start db
curl -s localhost:8080/health      # {"status":"ok"} again after a few seconds
```
```text
{"error":"DATABASE_UNAVAILABLE","message":"The database is not reachable right now. Try again shortly."} HTTP 503
```

## 13.7 Inspect the rows in PostgreSQL

```bash
docker compose exec db psql -U twitter -d twitter -c \
 "SELECT id, author_id, left(body,26) AS body, delivery, fan_out_rows, idempotency_key FROM tweets ORDER BY id"
```
After a fresh `./scripts/demo.sh`:
```text
 id | author_id |            body            | delivery | fan_out_rows | idempotency_key
----+-----------+----------------------------+----------+--------------+-----------------
  1 |         5 | Hello from eve             | PUSH     |            2 |
  2 |         1 | ada tweet 1 (before she is | PUSH     |            3 |
  3 |         1 | ada tweet 2 (celebrity, no | PULL     |            1 |
  4 |         5 | Posted once                | PUSH     |            2 | eve-post-001
  7 |         5 | Sent 8 times, stored once  | PUSH     |            2 | race-key-1
```
(Ids 5 and 6 are missing: the losers of the race used them. Your gap may differ.)

Where each timeline row lives, and whether the counter matches reality:
```bash
docker compose exec db psql -U twitter -d twitter -c \
 "SELECT user_id, count(*) AS inbox_rows FROM timeline_entries WHERE user_id<=5 GROUP BY user_id ORDER BY user_id"
docker compose exec db psql -U twitter -d twitter -c \
 "SELECT u.id, u.handle, u.follower_count, (SELECT count(*) FROM follows f WHERE f.followee_id=u.id) AS real_followers FROM users u WHERE u.id<=5 ORDER BY u.id"
```
```text
 user_id | inbox_rows
---------+------------
       1 |          2
       2 |          3
       3 |          1
       5 |          3

 id | handle | follower_count | real_followers
----+--------+----------------+----------------
  1 | ada    |             12 |             12
  2 | bob    |              0 |              0
  3 | carol  |              0 |              0
  4 | dave   |              0 |              0
  5 | eve    |              1 |              1
```
`follower_count` equals the real number of `follows` rows for every user, even after the race.
Ada's celebrity tweet 3 is in **no one's** inbox except her own (`user_id = 1`). Prove it:
```bash
docker compose exec db psql -U twitter -d twitter -c "SELECT user_id FROM timeline_entries WHERE tweet_id = 3"
```
Expected: one row, `user_id = 1`.

## 13.8 Stop the project

```bash
docker compose down        # stop and remove containers; keep the data volume
docker compose down -v     # also delete the data (a fresh start next time)
```

## 13.9 Likely problems and quick fixes

| Symptom | Fix |
|---|---|
| `port is already allocated` | Another program uses 8080 or 5433. Stop it or change the host-side ports in `compose.yaml`. |
| `curl: (7) Failed to connect` right after `up` | The app waits for PostgreSQL. Wait 10 seconds, run `docker compose logs app`. |
| Demo gives `USER_NOT_FOUND` or unexpected ids | The data is not fresh. Run `docker compose down -v` and `up --build -d` again. |
| First build is slow or fails downloading | Maven needs internet access for the first build. Retry; check proxy/VPN. |
| `Syntax error: "(" unexpected` | You ran `sh demo.sh`. Use `bash scripts/demo.sh`. |
| Editing `schema.sql` has no effect | It runs only when the data volume is empty. Use `docker compose down -v`. |
| JSON errors on Windows PowerShell | Use the PowerShell commands below, or Git Bash. |

## 13.10 PowerShell alternative (**not tested**)

```powershell
$h = @{ 'Content-Type' = 'application/json' }
Invoke-RestMethod -Method Post -Uri http://localhost:8080/users -Headers $h -Body '{"handle":"ada","displayName":"Ada"}'
Invoke-RestMethod -Method Put  -Uri http://localhost:8080/users/2/following/5
Invoke-RestMethod -Method Post -Uri http://localhost:8080/users/5/tweets -Headers $h -Body '{"body":"Hello from eve"}'
Invoke-RestMethod -Uri http://localhost:8080/users/2/timeline | ConvertTo-Json -Depth 5
```
`Invoke-RestMethod` throws on `4xx`/`5xx` and shows the error body in the exception details; for clean status codes use Git Bash with the curl commands.

---

# PART 14 — Connect the design to the implementation

## 14.1 Design decision → where it lives → how to see it

| System design decision | Why it matters | Diagram or database element | Code file and method | How I can observe it running |
|---|---|---|---|---|
| **Choose PUSH or PULL per tweet by follower count (the unique feature)** | Keeps celebrity writes bounded (Part 4: 10 trillion rows/day avoided) | 5.2/5.3 flows, 8.4 diagram | `DeliveryPolicy.choose`, `TwitterService.postTweet` | Demo step 5: `"delivery":"PULL","timelineRowsWritten":1` vs step 3: `PUSH`, `3` |
| **Fan-out in one set-based statement** | No per-follower round trips | `follows_followee_idx`, `timeline_entries` | `TwitterRepository.fanOutToFollowers` | `timelineRowsWritten` equals followers + 1 |
| **Remember the choice on the tweet** | No duplicates, no vanishing tweets when counts change | `tweets.delivery` (CHECK) | `TwitterRepository.insertTweet` | `SELECT delivery, fan_out_rows FROM tweets` (13.7); threshold-crossing test (PUSH → PULL → PUSH) |
| **Merge inbox + pulled tweets in one query** | The user sees one timeline | `tweets_pull_idx`, PK of `timeline_entries` | `TwitterRepository.readTimeline` | Demo step 6: items with `source` `INBOX` and `PULLED` interleaved by id |
| **Cursor paging** | Stable under new tweets, bounded cost | none (query shape) | `TwitterService.timeline`, `readTimeline` | Demo step 7: `nextBefore`, then `?before=` |
| **Tweet + copies commit together** | No half-delivered tweet | — | `Db.inTransaction`, `TwitterService.postTweet` | **Not directly observable in the demo.** I did not simulate a crash; it relies on PostgreSQL transaction guarantees |
| **Safe retry** | Network retries must not duplicate tweets | `tweets_idempotency_uq` (partial unique) | `TwitterRepository.insertTweet` (`ON CONFLICT`), `TwitterService.replay` | Demo step 8; Race A: 7×`200` + 1×`201`, one row |
| **Atomic follower counter** | Correct counts under concurrency; input to the rule | `users.follower_count` CHECK ≥ 0 | `TwitterRepository.adjustFollowerCount` | Race B: count rises by exactly 10; 13.7 counter = real count |
| **Idempotent follow/unfollow** | Double clicks and retries are harmless | `follows` PK | `insertFollow`, `deleteFollow`, `TwitterService.follow/unfollow` | Repeat `PUT`: second reply has `"changed":false`, count unchanged |
| **Unfollow cleans the inbox** | You stop seeing the author | `timeline_entries` | `deleteInboxEntriesFromAuthor` | Demo step 10: Bob's timeline loses both Ada tweets |
| **Database as last guard** | Bugs cannot store bad data | `CHECK`, `UNIQUE`, `FOREIGN KEY` | `db/schema.sql` | Try an insert of a 0-length body in `psql`: the `CHECK` rejects it |
| **Fail fast when the database is down** | Clear, retryable answers | — | `Db` timeouts, `Failure.fromSql` | `docker compose stop db` then any call → `503` |
| **Partial index for PULL tweets** | Pull lookups stay fast as tweets grow | `tweets_pull_idx` | `readTimeline` (`LATERAL` part) | `EXPLAIN` showed it on my 2M-tweet scratch data. Not reproducible with the small demo data (the planner prefers a scan for tiny tables). |

## 14.2 What the working project demonstrates

Hybrid fan-out with a stored per-tweet decision; a merged, cursor-paged timeline; safe retry; a concurrency-safe counter; idempotent follow/unfollow; constraint-backed correctness; clear errors; fast failure when PostgreSQL is down.

## 14.3 Discussed only, **not implemented**

Authentication and rate limits; load balancer and many app servers; connection pool; timeline cache; message queue and async fan-out workers; sharding and replicas; backfill when you follow someone; retention/trimming of inbox rows; tweet delete/edit; likes, replies, retweets, media, search, trends, notifications; the `has_pull_tweets` read optimization; sharded counters; multi-region.

**Why they were left out:** each needs extra infrastructure or a lot of extra code, and none is needed to learn the core idea. The goal is a project you can read in an hour and explain without notes. Adding Redis or Kafka would also break the rule of Java + PostgreSQL + Docker only.

## 14.4 What to build next (in order of learning value)

1. **Backfill on follow:** when Bob follows Eve, copy Eve's latest 50 PUSH tweets into Bob's inbox. Think about what happens if Eve tweets during the copy.
2. **Retention:** a scheduled job that keeps only the newest 500 inbox rows per user. Observe the table size.
3. **`has_pull_tweets` flag** (Part 11) and re-run `EXPLAIN` to see the per-followee probes disappear.
4. **A connection pool** (for example HikariCP) and measure latency before/after.
5. **Asynchronous fan-out inside PostgreSQL:** a `fanout_jobs` table with a worker that uses `FOR UPDATE SKIP LOCKED`. This teaches the queue trade-offs without adding Kafka.
6. **Tweet delete** that must clean inboxes (it exposes why derived data is hard).

## 14.5 Feature traceability checklist (second fill, final)

| Requirement | Architecture | API | Database | Java files | Runnable demonstration | Interview |
|---|---|---|---|---|---|---|
| FF1–FF3 Choose PUSH/PULL and fan out | `TwitterService` decides via `DeliveryPolicy`; repository fans out (5.2, 5.3) | `POST /users/{id}/tweets` | `tweets.delivery`, `timeline_entries`, `follows_followee_idx` | `DeliveryPolicy`, `TwitterService.postTweet`, `TwitterRepository.fanOutToFollowers` | Demo steps 2, 3, 5; 13.5 | U1–U6 |
| FF4 Store the choice | Stored on the tweet (7.2) | field `delivery` | `tweets.delivery` CHECK | `TwitterRepository.insertTweet` | Step 5; 13.7 SQL; threshold-crossing test | U5, U8 |
| FF5 Merge two paths without duplicates | Read path (5.3) | `GET /users/{id}/timeline` | `tweets_pull_idx`, PK of `timeline_entries` | `TwitterRepository.readTimeline`, `TwitterService.timeline` | Steps 6, 7 | U3, U4, Q37, Q38 |
| FF6 Visible cost | Response contract | `timelineRowsWritten` | `tweets.fan_out_rows` | `TwitterService.postTweet` | Steps 2, 3, 5 | U2 |
| FF7 Unfollow cleans both paths | Service transaction | `DELETE …/following/…` | `follows` PK; delete from `timeline_entries` | `TwitterService.unfollow`, `deleteInboxEntriesFromAuthor` | Step 10 | U9 |
| Threshold crossing | Per-tweet decision | `GET /users/{id}` (`celebrity`) | none | `DeliveryPolicy.isCelebrity` | Steps 4, 12; PUSH→PULL→PUSH test | U7 |
| Safe retry (supporting rule) | Unique index decides | `Idempotency-Key` header | `tweets_idempotency_uq` | `insertTweet`, `TwitterService.replay` | Step 8, Race A | Q8, Q19 |
| Concurrent counter (input of the rule) | Atomic update | `PUT …/following/…` | `follower_count` | `adjustFollowerCount` | Race B | Q18 |

The feature appears in **every** column of its rows, including a runnable demonstration.

---

# PART 15 — Interview questions and answers

How to use this: read the **Simple answer** aloud until it sounds like you. Read **Understand it** so you could explain it differently if asked. Practise the **Follow-up**. Questions go from easy to hard. Words in **bold** are defined the first time they appear.

---

## Level 1 — Requirements and scope

### Q1. What problem does Twitter's backend solve?
**Simple answer:** Showing each person a fresh, personal list of tweets from the people they follow, fast, for a huge number of people.
**Understand it:** Storing tweets is easy. Building *your* list is hard because it depends on who you follow, and everybody opens the app many times a day. Reads are far more frequent than writes (about 30 to 1 in my estimate).
**Follow-up — "What is hard about it?"** The few accounts with millions of followers. One tweet from them affects millions of timelines.

### Q2. What did you build and what did you leave out?
**Simple answer:** Users, follow/unfollow, post a tweet, a home timeline with paging, and hybrid fan-out. I left out login, likes, replies, retweets, media, search, trends and notifications.
**Understand it:** I picked the smallest set that still shows the real design problem. Everything left out is listed as a future option, not pretended to exist.
**Follow-up — "Why no login?"** It does not change the timeline design, and it would hide the lesson. I state it as an assumption; in real life the user id would come from a verified token.

### Q3. What are the most important operations and how do they compare in load?
**Simple answer:** Reading the timeline is the most frequent, posting is much rarer, follow/unfollow are in between.
**Understand it:** With 300M daily users opening the timeline 10 times, that is about 35,000 reads/s versus about 1,200 tweets/s. That ratio tells you to spend effort at write time to make reads cheap.
**Follow-up — "What if the ratio were reversed?"** Then fan-out on write would waste work. Pull (build on read) would be better.

---

## Level 2 — Architecture and request flow

### Q4. Walk me through posting a tweet.
**Simple answer:** The API receives the JSON, the service opens a transaction, reads the author's follower count, picks PUSH or PULL, saves the tweet, and either copies it to followers' timeline rows or not. Then it commits and answers `201`.
**Understand it:** For Eve (1 follower) the response says `PUSH` and 2 rows written. For Ada (3 followers = celebrity) it says `PULL` and 1 row written.
**Follow-up — "What if the server crashes in the middle?"** The transaction never commits, so PostgreSQL throws everything away. No tweet without its copies.

### Q5. Why separate `Api`, `TwitterService` and `TwitterRepository`?
**Simple answer:** Each has one job, so each changes for one reason: HTTP, rules, or SQL.
**Understand it:** If I change the URL style, only `Api` changes. If the celebrity rule changes, only `DeliveryPolicy` changes. If I swap databases, only the repository and `Db` change.
**Follow-up — "Where do you validate?"** Three places: shape in `Api`, business rules in the service, never-break rules in the database (`CHECK`, `UNIQUE`, `FOREIGN KEY`).

### Q6. Why one app and not microservices?
**Simple answer:** At this size a single service is simpler, faster to understand and has fewer ways to fail.
**Understand it:** Microservices help when teams and load need independent scaling, but they add network calls, partial failures and deployment work. I would split timeline, tweet and graph services only when measurements or team size demand it.
**Follow-up — "What would you split first?"** The timeline/fan-out part, because it has the most write load and different scaling needs.

---

## Level 3 — API design

### Q7. Why `PUT` to follow and not `POST`?
**Simple answer:** `PUT` means "make this relationship exist", so repeating it changes nothing. `POST` usually means "create a new thing" each time.
**Understand it:** A double click on Follow must not add two to the counter. With `PUT`, the second call returns `changed:false`.
**Follow-up — "How is that safe inside?"** The `follows` primary key rejects a second row, and the counter increases only when a row was really inserted.

### Q8. What does idempotent mean, and where do you use it?
**Simple answer:** Doing it twice has the same result as doing it once. I use it for follow, unfollow and (with a key) posting a tweet.
**Understand it:** Mobile networks drop responses. The client retries. Without idempotency the retry makes a duplicate tweet. With an `Idempotency-Key`, the server returns the original tweet with `replayed:true`.
**Follow-up — "What if the same key comes with different text?"** I return `409 IDEMPOTENCY_KEY_REUSED`. It is probably a client bug, and guessing would hide it.

### Q9. Why a cursor (`before=id`) instead of page numbers?
**Simple answer:** New tweets arrive while you scroll. Page numbers shift and you see repeats or skip items; a cursor continues exactly after the last tweet you saw.
**Understand it:** "Give me tweets older than id 2" always means the same thing. It also stays fast on deep scrolls, because there is no `OFFSET` to skip over.
**Follow-up — "How do you know there is a next page?"** I ask the database for `limit + 1` rows. The extra row only proves there is more; I do not return it.

---

## Level 4 — Database modeling and indexes

### Q10. Describe your tables.
**Simple answer:** `users` (with a follower counter), `follows` (who follows whom), `tweets` (the text and how it is delivered) and `timeline_entries` (each user's precomputed timeline).
**Understand it:** `tweets` is the single source of truth for content. `timeline_entries` is *derived* data: it can be rebuilt from `follows` and `tweets`.
**Follow-up — "Why not just query tweets joined with follows?"** That is pull: it joins hundreds of accounts on every read, the most common operation. Precomputing moves that work to write time.

### Q11. Why store a copy of tweet references in `timeline_entries`? Isn't that duplicated data?
**Simple answer:** Yes, on purpose. It is called **denormalization**: extra copies make reads fast, and the cost is more writes and storage.
**Understand it:** Each row is only two numbers (user id, tweet id), not the tweet text. The text stays in one place.
**Follow-up — "What is the risk?"** Copies can get out of date (for example after an unfollow), so I update them in the same transaction.

### Q12. Which indexes did you create and why?
**Simple answer:** `follows_followee_idx` (who follows X, for fan-out), the primary key of `timeline_entries` (newest rows for a user), and a partial index `tweets_pull_idx` (only celebrity tweets, per author, newest first).
**Understand it:** An **index** is a sorted shortcut. A **partial index** includes only rows matching a condition, here `delivery='PULL'`, so it stays small.
**Follow-up — "Why no more indexes on `timeline_entries`?"** It is the hottest write table. Each index makes every fan-out insert slower.

### Q13. Why a `follower_count` column instead of counting rows?
**Simple answer:** Posting needs the count every time. Reading one number is fast; counting millions of rows is slow.
**Understand it:** The cost is keeping it correct. I change it in the same transaction as the follow row, and with `count = count + 1` so concurrent requests cannot lose an update.
**Follow-up — "What if counter and rows disagree?"** A job could recompute counts from `follows`. In my tests they always matched.

### Q14. Why `BIGINT IDENTITY` ids, and why are there gaps?
**Simple answer:** They are increasing, so "newer" means "bigger", which makes cursors easy. Gaps appear because rejected inserts still use up numbers.
**Understand it:** In the race test, eight identical posts competed; the losers had already taken ids 5 and 6.
**Follow-up — "Is that a problem?"** No, ids only need to be unique and ordered. A gap-free id would need a slow global lock.

---

## Level 5 — Capacity estimates

### Q15. Estimate the load.
**Simple answer:** 300M daily users × 10 timeline opens = 3B reads/day ≈ 35k/s average, about 100k/s at peak. 100M tweets/day ≈ 1,200/s.
**Understand it:** Divide per-day numbers by about 86,400 seconds. Then multiply by about 3 for a peak. These are assumptions, not real data.
**Follow-up — "What decision does that give you?"** Precompute timelines, and keep every read query bounded.

### Q16. Why does the celebrity case dominate the estimate?
**Simple answer:** 2% of tweets from celebrities with 5M followers is 10 trillion timeline rows/day, about 500 times more than all other tweets.
**Understand it:** Normal tweets: 98M × 200 followers ≈ 19.6 billion rows/day. Celebrity tweets: 2M × 5M = 10 trillion. The tail is heavier than everything else together.
**Follow-up — "If celebrities were only 0.01% of tweets?"** 10,000 tweets × 5M = 50 billion rows/day. That is still more than 2× the normal load, so the feature still pays off. Always redo the arithmetic when assumptions change.

### Q17. How much storage do you need?
**Simple answer:** Tweets are about 30 GB/day at 300 bytes each (about 11 TB/year). Timeline rows are more, about 1.4 TB/day, so you keep only the newest few hundred per user.
**Understand it:** Timeline rows are derived and rebuildable, so you can delete old ones. Tweet text is the only copy, so you protect it.
**Follow-up — "Does your project trim?"** No. That is a stated limitation.

---

## Level 6 — Concurrency and consistency

### Q18. Ten people follow Ada at the same instant. What happens to her counter?
**Simple answer:** It goes up by exactly ten, because the update `follower_count = follower_count + 1` is atomic in the database.
**Understand it:** The wrong way is read the number in Java, add one, write it back. Two requests read 5, both write 6, one follow is lost. I tested ten parallel follows: the count rose by exactly 10.
**Follow-up — "Any downside?"** Those updates queue on one row, so a very famous account has a hot row. Sharded or asynchronous counters fix that, at the cost of exactness.

### Q19. Eight identical post requests arrive together. What do you store?
**Simple answer:** One tweet. The unique index on `(author_id, idempotency_key)` lets exactly one insert win; the rest return the original tweet.
**Understand it:** I saw one `201` and seven `200`, and one row in `tweets`.
**Follow-up — "Where is the race resolved?"** In PostgreSQL, not in Java. A Java lock would not work across several app servers.

### Q20. What isolation level do you use?
**Simple answer:** The default, `READ COMMITTED`.
**Understand it:** Each problem is solved by a unique key or an atomic update, and both work correctly at that level. A stricter level would add retries without fixing anything here.
**Follow-up — "When would you raise it?"** If a rule depended on reading several rows and then writing based on them, for example "a user may have at most 5 pinned tweets".

### Q21. Someone follows Ada while her fan-out is running. Do they get the tweet?
**Simple answer:** Maybe not. The fan-out copies to the followers that existed when its statement started.
**Understand it:** For a social feed that is acceptable: the new follower sees her next tweets. For money it would not be.
**Follow-up — "How would you close that gap?"** Lock the follower list during the fan-out (hurts follows), or do a short backfill after a follow, which I list as a next step.

---

## Level 7 — Failures and recovery

### Q22. What happens if PostgreSQL is down?
**Simple answer:** The API answers `503 DATABASE_UNAVAILABLE` quickly, and works again when the database returns.
**Understand it:** `Db` uses a 3-second connect timeout and `Failure.fromSql` maps connection errors to `503`. I stopped the database and confirmed the answer and the recovery.
**Follow-up — "Why not buffer the tweets?"** That needs a durable queue. It is a future option, and then posts could be accepted but delayed.

### Q23. What if the app crashes after saving the tweet but before copying it?
**Simple answer:** That cannot be seen, because both steps are in one transaction. A crash means rollback.
**Understand it:** Either the tweet and all copies exist, or none do.
**Follow-up — "And if it crashes after commit but before replying?"** The client sees a timeout and retries. With an `Idempotency-Key`, the retry returns the same tweet.

### Q24. What if `timeline_entries` is lost or damaged?
**Simple answer:** You rebuild it from `follows` and `tweets`, because it is derived data.
**Understand it:** That is why I treat `tweets` as precious and the inbox as disposable. Rebuilding is slow at large scale, so you would also keep backups.
**Follow-up — "Is a rebuild job in the project?"** No.

---

## Level 8 — Bottlenecks and scaling

### Q25. What breaks first as traffic grows?
**Simple answer:** Probably, in this order: connection handling, fan-out write load, the size of `timeline_entries`, the per-followed-account read lookups, the hot counter row.
**Understand it:** That is an expectation, not a fact. The rule is: measure, then fix the thing measured.
**Follow-up — "What do you measure?"** Post latency by `fan_out_rows`, `EXPLAIN (ANALYZE, BUFFERS)` of the timeline query, table sizes, and lock waits on `users`.

### Q26. Where would you add a cache?
**Simple answer:** In front of the timeline read: keep each active user's newest timeline in memory.
**Understand it:** It cuts database load but adds cache invalidation: unfollows, deletes and new pushes must update or evict it. A stale cache can show a tweet that was removed.
**Follow-up — "Is it in your project?"** No, it is future work.

### Q27. When would you move fan-out to a queue?
**Simple answer:** When posting latency for large PUSH fan-outs hurts, or fan-out spikes hit the database.
**Understand it:** The tweet is stored in a small transaction; workers copy it later in batches. You gain speed and scalability, and you lose the "all or nothing" guarantee, so you must handle retries, duplicates and "posted but not delivered yet".
**Follow-up — "How could you try this with only PostgreSQL?"** A `fanout_jobs` table with a worker that claims rows using `FOR UPDATE SKIP LOCKED`.

### Q28. How would you shard it?
**Simple answer:** `timeline_entries` and `follows` by user id; `tweets` by tweet id or time.
**Understand it:** A timeline read touches one user's rows, so sharding by user keeps it on one machine. The cost: operations that cross users (fan-out to followers on many shards) become distributed.
**Follow-up — "What is the danger of sharding `tweets` by time?"** All new writes hit the newest shard, a hot spot.

---

## Level 9 — Alternatives and trade-offs

### Q29. Push, pull or hybrid?
**Simple answer:** Hybrid: push for normal accounts, pull for celebrities.
**Understand it:** Push makes reads cheap but writes explode for popular accounts. Pull makes writes cheap but every read is heavy. Hybrid caps write cost and keeps reads small.
**Follow-up — "When is pure push fine?"** If no account is large, for example a company-internal tool.

### Q30. Counter column or `COUNT(*)`?
**Simple answer:** Counter, because the post path needs the number on every request.
**Understand it:** `COUNT(*)` is always right, but slow for big accounts. A counter is fast but must be kept in sync.
**Follow-up — "What would make you choose `COUNT(*)`?"** Small accounts or rare use.

### Q31. Order by id or by timestamp?
**Simple answer:** By id here: one number, unique, easy to use as a cursor.
**Understand it:** With timestamps two tweets can tie, so you need `(created_at, id)` as the cursor. One caveat of ids: they are given at insert, not commit, so a tweet that commits late can be missed by someone who already loaded newer ones.
**Follow-up — "How do big systems handle it?"** They use time-based sortable ids and accept small ordering differences.

---

## Level 10 — Java code and class responsibilities

### Q32. Why plain Java and not Spring Boot?
**Simple answer:** With seven endpoints, plain Java keeps every step visible. Spring Boot would be fine and would hide some wiring.
**Understand it:** I used JDK `HttpServer`, JDBC and Jackson. Spring would give me annotations for routing, a connection pool and validation for free, which I should learn next.
**Follow-up — "What do you lose?"** A pool, configuration, metrics and a lot of production features.

### Q33. Where do transactions start and end?
**Simple answer:** In the service, via `db.inTransaction`. The repository never starts or commits one.
**Understand it:** The service knows which steps belong together (for example insert tweet, fan-out, record cost). The repository only knows single statements.
**Follow-up — "What happens on an exception?"** `Db` rolls back, rethrows, and `Api` turns it into an error response.

### Q34. How do you prevent SQL injection?
**Simple answer:** I only use `PreparedStatement` with `?` placeholders. User text is sent as data, never added to the SQL string.
**Understand it:** Even a tweet containing `'; DROP TABLE tweets; --` is just text.
**Follow-up — "Anything else?"** Body size limit, unknown JSON fields rejected, length checks, ports bound to localhost.

### Q35. What does `Optional` and `ON CONFLICT DO NOTHING` do together?
**Simple answer:** If the insert is blocked by a unique key, the database returns no row; Java sees an empty `Optional` and takes the "replay" path.
**Understand it:** It turns a race into an ordinary branch of code without catching exceptions.
**Follow-up — "Why not check first, then insert?"** Two requests can both check and both insert. Only the unique index is race-free.

---

## Level 11 — SQL and PostgreSQL

### Q36. Explain the fan-out SQL.
**Simple answer:** `INSERT INTO timeline_entries SELECT follower_id, ? FROM follows WHERE followee_id = ?` adds one timeline row for every follower in one statement.
**Understand it:** One round trip instead of one per follower. It uses `follows_followee_idx`.
**Follow-up — "What if the author has 5 million followers?"** That statement would run for a long time inside one transaction. That is exactly why those authors are PULL.

### Q37. What does `CROSS JOIN LATERAL` do in the timeline query?
**Simple answer:** For each account I follow, it runs a small subquery that takes only that account's newest celebrity tweets.
**Understand it:** A normal join cannot use a `LIMIT` per row. `LATERAL` lets the inner query refer to the outer row (`f.followee_id`), so each followed account contributes at most `limit` rows.
**Follow-up — "What does it cost?"** One index probe per followed account, most finding nothing. At 305 followed accounts about 0.8 ms in my scratch data.

### Q38. How did you check the query is efficient?
**Simple answer:** I ran `EXPLAIN (ANALYZE, BUFFERS)` on a scratch database with 2M tweets and about 1M timeline rows.
**Understand it:** My first version joined `tweets` before applying the `LIMIT` and, on skewed data, read about 15,500 buffers. I changed it to cut the inbox to one page of ids first; it dropped to about 1,100.
**Follow-up — "Is that a benchmark?"** No. It proves the plan shape on one machine with synthetic data. It is not throughput.

### Q39. What is a partial index and why is it right here?
**Simple answer:** An index over only the rows that satisfy a condition. `tweets_pull_idx` covers only `PULL` tweets.
**Understand it:** Billions of normal tweets are not in it, so it is small and cached well.
**Follow-up — "What is the catch?"** The query must include the same condition (`delivery='PULL'`) or PostgreSQL cannot use it.

---

## Level 12 — Docker

### Q40. What does your Dockerfile do?
**Simple answer:** Two stages: build the jar with Maven, then copy only the jar into a small Java runtime image that runs as a non-root user.
**Understand it:** The final image has no Maven and no source code, so it is smaller and safer.
**Follow-up — "How do you know it works?"** GitHub Actions builds the image, starts both containers and runs 31 end-to-end checks on every push.

### Q41. What does `compose.yaml` set up?
**Simple answer:** Two containers: PostgreSQL and the app. The app waits until the database is healthy.
**Understand it:** `schema.sql` is mounted into `docker-entrypoint-initdb.d`, so it runs once when the data volume is new. A named volume keeps data across restarts. `down -v` deletes the volume.
**Follow-up — "Why bind ports to 127.0.0.1?"** The demo has no login; it must not be reachable from other machines.

---

## Unique feature — Celebrity-Aware Hybrid Fan-out

### U1. Why did you choose this feature?
**Simple answer:** It is the central design problem of Twitter: fast timelines for everyone without giving celebrities' tweets an impossible write cost.
**Understand it:** I compared it with trending hashtags and mute filtering. Trends is a side pipeline; muting is a simple filter. Hybrid fan-out teaches the core read/write trade-off and is small enough to build with PostgreSQL alone.
**Follow-up — "Why not just pick pull for everyone?"** Reads are the most frequent operation; pull makes every read heavy.

### U2. Explain it in thirty seconds.
**Simple answer:** When someone tweets, if they have fewer followers than a threshold I copy the tweet to each follower's timeline. If they have more, I do not copy it; followers fetch it when they read. The read merges both sources.
**Understand it:** The response of a post shows it: `PUSH` with 3 rows written, or `PULL` with 1.
**Follow-up — "What threshold?"** The demo uses 3. In real life it is tuned from measurements: how many rows per tweet the database can absorb, and how many followed celebrities a reader can afford.

### U3. What is the data model for it?
**Simple answer:** `tweets.delivery` (PUSH or PULL), `tweets.fan_out_rows`, `users.follower_count`, the `timeline_entries` table, and the partial index `tweets_pull_idx`.
**Understand it:** `follows_followee_idx` supports the push; the partial index supports the pull.
**Follow-up — "Why `fan_out_rows`?"** It is observability: you can query how much each tweet cost to deliver.

### U4. How does the timeline avoid duplicates?
**Simple answer:** Each tweet has exactly one delivery value, and the two halves of the query each return only their own kind.
**Understand it:** The inbox half returns rows copied at post time. The pulled half returns only `PULL` tweets, and `PULL` tweets are never copied to followers. They cannot overlap.
**Follow-up — "What about the author's own PULL tweet?"** The author gets one row in their own inbox. The pull half never includes yourself, because you cannot follow yourself.

### U5. Why store the choice on the tweet?
**Simple answer:** So a tweet keeps its path forever, even if the author's follower count changes later.
**Understand it:** If I recomputed "is the author a celebrity now?" on every read, then when Ada dropped from 3 to 2 followers, her old pulled tweets would vanish, or old pushed tweets would show twice.
**Follow-up — "Did you test this?"** Yes: an author went from 2 to 3 to 2 followers. Tweets were PUSH, PULL, PUSH, and a follower saw all three once, in order.

### U6. What is the exact rule and where is it?
**Simple answer:** `DeliveryPolicy.choose`: followers ≥ threshold means PULL, otherwise PUSH. `TwitterService.postTweet` calls it inside the post transaction.
**Understand it:** It uses the follower count at that moment. It is pure Java, with no database access, so it is easy to test and explain.
**Follow-up — "What if the count is slightly stale?"** The tweet may go the "wrong" way by a few followers. That is harmless because the choice is stored.

### U7. What happens when an author crosses the threshold?
**Simple answer:** Earlier tweets stay PUSH, later ones become PULL. Both appear correctly once.
**Understand it:** Going back down works the same way: old PULL tweets stay pulled, new tweets are PUSH again.
**Follow-up — "Could the author's tweet be lost at the boundary?"** No. The tweet is stored first, and exactly one delivery path is chosen for it.

### U8. How do you prove the design is correct?
**Simple answer:** Four guarantees: the tweet and its copies commit together, the choice is stored per tweet, the read halves are disjoint, and the counter is atomic.
**Understand it:** I then checked them by running: parallel duplicate posts gave one tweet, parallel follows gave an exact counter, and paging by 4 returned the same list as one big read with no repeats.
**Follow-up — "What did you not test?"** A crash during fan-out and a very large fan-out. I rely on PostgreSQL's transaction guarantees for the crash case.

### U9. What happens on unfollow?
**Simple answer:** In one transaction the follow row is removed, the counter goes down, and that author's tweets are deleted from the reader's inbox. Pulled tweets disappear because the pull query needs a follow row.
**Understand it:** After Bob unfollowed Ada, both her tweets (one PUSH, one PULL) vanished from his timeline.
**Follow-up — "Is deleting inbox rows expensive?"** It costs roughly the number of that author's tweets in this reader's inbox. The alternative, filtering on every read, makes all reads heavier.

### U10. What are the limitations?
**Simple answer:** No backfill on follow, no trimming of old timeline rows, a hot counter row, a read cost that grows with accounts followed, and a threshold based only on follower count.
**Understand it:** I say them openly. A demo that claims to solve everything is not believable.
**Follow-up — "Which one hurts first?"** Probably the per-followed-account lookup for readers who follow thousands of accounts, or the size of `timeline_entries`. I would measure to see.

### U11. How would you evolve it?
**Simple answer:** Add a flag so reads only probe accounts that have PULL tweets, trim inboxes, add a pool and replicas, then a cache and an asynchronous fan-out queue.
**Understand it:** Each step addresses something I can measure, and each has a cost (staleness, delays, complexity).
**Follow-up — "What would the flag do?"** A `has_pull_tweets` column set when an author first posts a PULL tweet. The pull half joins only those followees, so a reader who follows 2,000 accounts but 5 celebrities does 5 probes, not 2,000.

### U12. The interviewer says: "Now 20% of users are celebrities." What do you do?
**Simple answer:** I redo the numbers. If many accounts are above the threshold, readers follow many pull accounts and reads get heavy, so the threshold or the read path needs rethinking.
**Understand it:** The method matters more than the answer: (1) change the assumption, (2) recompute rows written and rows read, (3) see which side now dominates, (4) adjust. Options: raise the threshold, cache pulled results per reader, precompute for the *active* readers only, or push to active followers and pull for the inactive ones.
**Follow-up — "And if reads were rare and writes frequent?"** Pull everywhere. A precomputed timeline is wasted work if few people read it.

---

## How to reason when the interviewer changes the assumptions

1. **Say what changed** out loud ("so reads are now rare").
2. **Redo the one calculation** that the decision depended on (rows written per tweet; rows read per timeline).
3. **Find the new bottleneck** (is it write volume, read latency, storage, a hot row?).
4. **Change the smallest thing** that fixes it and name its cost.
5. **Say what you would measure** to confirm.

---

## Mock interview walkthrough

**Interviewer:** "Design Twitter."

**You (about 3 minutes):**
"Let me confirm scope: post tweets, follow people, and read a home timeline with the newest tweets from people I follow. I will leave out search, trends, media and notifications. The key fact is that reads are much more common than writes, roughly 30 to 1. With 300 million daily users that is about 35,000 timeline reads a second and about 1,200 tweets a second.
Because of that, I precompute timelines: when someone tweets, I copy the tweet id into each follower's timeline table. That is called fan-out on write. A read becomes: take the newest page from my timeline table.
Data model: users with a follower counter, follows, tweets, and a timeline table of (user, tweet). The API: post a tweet, follow/unfollow, and get timeline with a cursor. I use a cursor instead of page numbers so new tweets do not cause repeats.
The problem is celebrities. If an account has five million followers, one tweet means five million inserts. Our estimate shows celebrity tweets would be about 500 times the write load of all other tweets together. So I use a hybrid: if the author has more followers than a threshold, I do not copy the tweet. I store it once, marked PULL. When a follower reads, the query merges their own timeline table with the newest PULL tweets from the accounts they follow."

**Interviewer:** "Go deeper on that. How do you avoid duplicates and what if the follower count changes?"

**You:** "I store the delivery choice on the tweet itself. A tweet is either PUSH or PULL for its whole life. The timeline query has two halves: the first returns rows copied for me, the second returns only PULL tweets from followed accounts. They cannot overlap. If Ada goes from 2 to 3 followers and back to 2, her tweets are PUSH, PULL, PUSH and a follower sees all three once. I tested that. If I instead recomputed 'is she a celebrity now' at read time, tweets would vanish or repeat whenever her count crossed the line."

**Interviewer:** "What are the trade-offs and what breaks first?"

**You:** "The hybrid has two code paths to keep consistent, and reads do a small lookup per account followed. There is no backfill when you follow someone, and the timeline table grows without trimming. At larger scale I expect connection handling first, then write load from fan-out, table size, and the hot counter row for very famous accounts. I would measure post latency by rows written, table size and lock waits before changing anything. First fixes: a connection pool, a flag to skip accounts that have no pull tweets, and trimming. Later: replicas, a timeline cache and a queue for asynchronous fan-out, each with a cost I would name."

**Interviewer:** "How do you keep it correct under concurrency?"

**You:** "I let the database arbitrate. The tweet and its copies are in one transaction. A unique index on author and idempotency key makes retries safe: I fired eight identical posts at once and got one tweet. The follower counter is updated with `count = count + 1`, which cannot lose updates: ten parallel follows raised it by exactly ten."

---

# FINAL CONSISTENCY CHECK

| Check | Result |
|---|---|
| System design is the main focus and comes before code | **Yes.** Parts 1–11 are design only and come before any code; code starts in Part 12. (By line count the code listings in Part 12 are the biggest block, simply because the full files are printed there. The teaching weight is in Parts 2–11 and 15.) |
| Exactly one title-specific unique feature | **Yes: Celebrity-Aware Hybrid Fan-out.** Candidates B (trending hashtags) and C (mute-aware timeline) were rejected and are **not** implemented. **One disclosure:** the post API also has *safe retry* (`Idempotency-Key`). I classify it as a core-flow correctness rule, not a second feature, and it can be deleted without affecting fan-out (Part 2.2). |
| Feature is useful, simple enough, and implemented | **Yes.** `DeliveryPolicy` (42 lines) + `postTweet` + `fanOutToFollowers` + `readTimeline`; all executed. |
| Feature appears in requirements, architecture, APIs, schema, code, runnable examples, interview prep | **Yes.** Part 3 (F3), Part 5 (5.2/5.3), Part 6 (6.5, 6.6), Part 7 (`tweets.delivery`, partial index), Part 12 (four files), Part 13 (13.5), Part 15 (U1–U12). Traceability tables in 2.4 and 14.5. |
| Diagrams match the actual files and behavior | **Yes.** The architecture diagram, class diagram (all 12 repository methods, `threshold()` included) and sequence diagrams follow the code. The **[FUTURE]** diagram in 5.4 is labeled and separate. |
| Every code file has Importance and Purpose explanations | **Yes** (12.2–12.17, each with Importance, Purpose, Connections, What to notice). |
| Comments are useful and natural | **Yes.** Comments explain intent, a trade-off or a non-obvious rule (for example why the inbox is limited before the join). |
| Runs on Java, PostgreSQL/SQL and Docker only | **Yes.** Runtime libraries are the PostgreSQL JDBC driver and Jackson, both inside the jar. No Redis, Kafka, frontend, cloud service or second database. |
| Sample commands and requests match the code | **Yes.** The responses in Part 13 were produced by `scripts/demo.sh` and extra checks against this exact code. |
| Interview answers are understandable and technically correct | I tried to keep them short and plain. Numbers in them come from Part 4 (assumptions) and Part 7.4 (my measurements). |

## What I could not verify (read this)

- The Docker and Maven builds run in GitHub Actions on Linux. Docker Desktop on Windows and macOS was not tested.
- The `EXPLAIN ANALYZE` timings come from PostgreSQL 16. The end-to-end checks passed on both 16 and the 17 image.
- The PowerShell commands (13.10) were not run.
- No throughput or load benchmark was run. The only timings are single-query `EXPLAIN ANALYZE` numbers on synthetic data.
- A server crash in the middle of fan-out was not simulated.
- Capacity numbers (Part 4) are assumptions, not measurements.

## Suggested way to study this

1. Read Parts 1–2 and say the feature aloud in 30 seconds (U2).
2. Do Part 4 on paper without looking.
3. Run Part 13 and watch `timelineRowsWritten` change from 3 to 1.
4. Break something on purpose: remove the unique index and rerun Race A; replace `count = count + 1` with read-then-write and rerun Race B. Seeing the failure is worth more than reading about it.
5. Practise the mock interview with a friend, then change one assumption and redo the reasoning steps.
