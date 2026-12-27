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
