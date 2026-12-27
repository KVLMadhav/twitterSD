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
