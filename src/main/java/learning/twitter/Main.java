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
