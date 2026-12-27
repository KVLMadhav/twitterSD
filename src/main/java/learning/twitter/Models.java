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
