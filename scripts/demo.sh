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
