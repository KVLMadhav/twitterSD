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
