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
