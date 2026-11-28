import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import org.postgresql.PGConnection;
import org.postgresql.copy.PGCopyInputStream;
import org.postgresql.util.PasswordUtil;

class SupabaseCutover {
    private static final Path RUNTIME = Path.of(".runtime");
    private static final Path DESTINATION_SETTINGS = RUNTIME.resolve("supabase.env");
    private static final Path PENDING_SETTINGS = RUNTIME.resolve("supabase.pending.env");
    private static final List<Service> SERVICES = List.of(
            new Service("USER", "user-service", "recurringflex_users", List.of("user_account")),
            new Service("SUBSCRIPTION", "subscription-service", "recurringflex_subscriptions",
                    List.of("plan", "subscription", "billing_attempt")),
            new Service("PAYMENT", "mock-payment-service", "recurringflex_payments",
                    List.of("billing_authorization")));
    private static final SecureRandom RANDOM = new SecureRandom();

    public static void main(String[] arguments) {
        try {
            switch (arguments.length == 1 ? arguments[0] : "") {
                case "check" -> {
                    try (var target = connectAdmin()) {
                        checkDestination(target);
                        System.out.println("Supabase administrator connection and empty schema names verified.");
                    }
                }
                case "copy" -> copyDatabases();
                case "verify" -> verifyServiceConnections();
                default -> throw new IllegalArgumentException("Expected check, copy, or verify.");
            }
        } catch (SQLException error) {
            System.err.println("PostgreSQL failed [" + error.getSQLState() + "]. " + error.getMessage());
            System.exit(1);
        } catch (IOException | IllegalArgumentException | IllegalStateException error) {
            System.err.println(error.getMessage());
            System.exit(1);
        }
    }

    private static Connection connectAdmin() throws SQLException {
        return connect(destinationUrl(), migrationRole() + "." + setting("SUPABASE_PROJECT_REF"),
                setting("SUPABASE_DB_PASSWORD"));
    }

    private static String migrationRole() {
        String role = System.getenv("SUPABASE_DB_USER");
        if (role == null || role.isBlank()) return "postgres";
        if (!role.matches("recurringflex_cutover_[a-f0-9]{12}")) {
            throw new IllegalArgumentException("Unexpected temporary cutover role.");
        }
        return role;
    }

    private static String destinationUrl() {
        String host = setting("SUPABASE_POOLER_HOST");
        String ref = setting("SUPABASE_PROJECT_REF");
        if (!host.matches("aws-\\d+-[a-z0-9-]+\\.pooler\\.supabase\\.com") || !ref.matches("[a-z0-9]{20}")) {
            throw new IllegalArgumentException("Use the hostname and project reference from Supabase's Session pooler.");
        }
        String certificate = System.getenv("SUPABASE_CA_CERT");
        String trust = certificate == null || certificate.isBlank()
                ? "sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory"
                : "sslrootcert=" + URLEncoder.encode(Path.of(certificate).toAbsolutePath().toString(), StandardCharsets.UTF_8);
        return "jdbc:postgresql://" + host + ":5432/postgres?sslmode=verify-full&" + trust;
    }

    private static String setting(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + key + " for the Supabase connection.");
        }
        return value;
    }

    private static Connection connect(String url, String user, String password) throws SQLException {
        var properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", "10");
        properties.setProperty("logServerErrorDetail", "false");
        return DriverManager.getConnection(url, properties);
    }

    private static void checkDestination(Connection target) throws SQLException {
        if (Files.exists(DESTINATION_SETTINGS) || Files.exists(PENDING_SETTINGS)) {
            throw new IllegalStateException("Supabase settings already exist. Verify the prior cutover before retrying.");
        }
        try (var query = target.prepareStatement("""
                SELECT current_user = ? AND current_database() = 'postgres'
                       AND has_database_privilege(current_database(), 'CREATE') AND rolcreaterole
                FROM pg_roles WHERE rolname = current_user
                """)) {
            query.setString(1, migrationRole());
            try (var rows = query.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new IllegalStateException("The Supabase migration login requires CREATE and CREATEROLE.");
                }
            }
        }
        for (var service : SERVICES) {
            try (var query = target.prepareStatement("""
                    SELECT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = ?)
                        OR EXISTS (SELECT 1 FROM pg_roles WHERE rolname = ?)
                    """)) {
                query.setString(1, service.schema());
                query.setString(2, service.schema());
                try (var rows = query.executeQuery()) {
                    rows.next();
                    if (rows.getBoolean(1)) {
                        throw new IllegalStateException("Supabase already contains the " + service.schema() + " schema or role.");
                    }
                }
            }
        }
    }

    private static void copyDatabases() throws IOException, SQLException {
        var local = readSettings(RUNTIME.resolve("postgres.env"));
        var credentials = new ArrayList<String>();
        var report = new ArrayList<String>();
        boolean createdPendingSettings = false;
        boolean commitStarted = false;
        try (var target = connectAdmin()) {
            target.setAutoCommit(false);
            execute(target, "SELECT pg_advisory_xact_lock(hashtext('recurringflex supabase cutover'))");
            checkDestination(target);
            for (var service : SERVICES) {
                byte[] bytes = new byte[32];
                RANDOM.nextBytes(bytes);
                String password = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                provision(target, service, password);
                copyService(local, target, service, report);
                credentials.add(service.key() + "URL=" + destinationUrl() + "&currentSchema=" + service.schema());
                credentials.add(service.key() + "USER=" + service.schema() + "." + setting("SUPABASE_PROJECT_REF"));
                credentials.add(service.key() + "PASSWORD=" + password);
            }
            try (var writer = Files.newBufferedWriter(PENDING_SETTINGS, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                createdPendingSettings = true;
                for (String line : credentials) {
                    writer.write(line);
                    writer.newLine();
                }
            }
            commitStarted = true;
            target.commit();
            Files.move(PENDING_SETTINGS, DESTINATION_SETTINGS);
        } finally {
            if (createdPendingSettings && !commitStarted) Files.deleteIfExists(PENDING_SETTINGS);
        }
        report.forEach(System.out::println);
        System.out.println("All tables committed to Supabase in one transaction.");
    }

    private static void provision(Connection target, Service service, String password) throws SQLException {
        String schema = service.schema();
        String verifier = PasswordUtil.encodeScramSha256(password.toCharArray());
        execute(target, "CREATE ROLE " + schema + " LOGIN NOINHERIT PASSWORD '" + verifier + "'");
        execute(target, "GRANT " + schema + " TO CURRENT_USER");
        execute(target, "CREATE SCHEMA " + schema + " AUTHORIZATION " + schema);
        execute(target, "SET LOCAL ROLE " + schema);
        execute(target, "REVOKE ALL ON SCHEMA " + schema + " FROM PUBLIC");
        execute(target, "SET LOCAL search_path TO " + schema);
    }

    private static void copyService(Properties local, Connection target, Service service, List<String> report)
            throws IOException, SQLException {
        String prefix = service.key();
        String url = local.getProperty(prefix + "URL", "");
        if (!url.equals("jdbc:postgresql://127.0.0.1:5433/" + service.schema())) {
            throw new IllegalStateException("The migration expects the project-local database for " + service.module() + ".");
        }
        try (var source = connect(url, local.getProperty(prefix + "USER"), local.getProperty(prefix + "PASSWORD"))) {
            source.setReadOnly(true);
            source.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            source.setAutoCommit(false);
            execute(source, "SET LOCAL DateStyle TO 'ISO, YMD'");
            execute(target, "SET LOCAL DateStyle TO 'ISO, YMD'");
            execute(target, Files.readString(Path.of(service.module(), "src/main/resources/schema.sql")));
            for (String table : service.tables()) {
                String sourceTable = "public." + table;
                String targetTable = service.schema() + "." + table;
                long expected = count(source, sourceTable);
                long copied;
                try (var stream = new PGCopyInputStream(source.unwrap(PGConnection.class),
                        "COPY " + sourceTable + " TO STDOUT WITH (FORMAT csv)")) {
                    copied = target.unwrap(PGConnection.class).getCopyAPI().copyIn(
                            "COPY " + targetTable + " FROM STDIN WITH (FORMAT csv)", stream);
                }
                if (copied != expected || count(target, targetTable) != expected) {
                    throw new IllegalStateException("Row count verification failed for " + targetTable + ".");
                }
                report.add(targetTable + ": " + copied + " rows verified");
            }
        }
        execute(target, "GRANT USAGE ON SCHEMA " + service.schema() + " TO postgres");
        execute(target, "GRANT SELECT ON ALL TABLES IN SCHEMA " + service.schema() + " TO postgres");
        execute(target, "RESET ROLE");
    }

    private static void verifyServiceConnections() throws IOException, SQLException {
        var settings = readSettings(DESTINATION_SETTINGS);
        for (var service : SERVICES) {
            String prefix = service.key();
            try (var connection = connect(settings.getProperty(prefix + "URL"),
                    settings.getProperty(prefix + "USER"), settings.getProperty(prefix + "PASSWORD"));
                 var query = connection.createStatement();
                 var rows = query.executeQuery("SELECT current_schema(), current_user")) {
                rows.next();
                if (!service.schema().equals(rows.getString(1)) || !service.schema().equals(rows.getString(2))) {
                    throw new IllegalStateException("Unexpected schema or role for " + service.module() + ".");
                }
                for (String table : service.tables()) count(connection, table);
                System.out.println(service.module() + " connected to its Supabase schema.");
            }
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static long count(Connection connection, String table) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT count(*) FROM " + table)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static Properties readSettings(Path path) throws IOException {
        var settings = new Properties();
        try (var reader = Files.newBufferedReader(path)) {
            settings.load(reader);
        }
        return settings;
    }

    private record Service(String envName, String module, String schema, List<String> tables) {
        String key() {
            return "RF_" + envName + "_DB_";
        }
    }
}
