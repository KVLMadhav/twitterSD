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
