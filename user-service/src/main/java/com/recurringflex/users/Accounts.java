package com.recurringflex.users;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

import com.recurringflex.support.JwtSecurity;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class Accounts {
    private static final Duration TOKEN_LIFETIME = Duration.ofHours(1);
    private static final String SELECT_ACCOUNT = """
            SELECT id, email, display_name AS "displayName", password_hash AS "passwordHash", role
            FROM user_account
            """;
    private final JdbcClient db;
    private final JwtEncoder tokens;
    private final String administratorEmail;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final String unknownAccountHash = passwords.encode(UUID.randomUUID().toString());

    Accounts(JdbcClient db, JwtEncoder tokens, @Value("${recurringflex.admin-email}") String administratorEmail) {
        this.db = db;
        this.tokens = tokens;
        this.administratorEmail = normalize(administratorEmail);
    }

    @Bean
    ApplicationRunner provisionAdministrator(@Value("${recurringflex.admin-password}") String password) {
        return arguments -> {
            if (!administratorEmail.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || administratorEmail.length() > 254
                    || password.length() < 12 || !isBcryptLength(password)) {
                throw new IllegalArgumentException("Configure a valid RF_ADMIN_EMAIL and RF_ADMIN_PASSWORD"
                        + " of at least 12 characters and at most 72 UTF-8 bytes");
            }
            var existing = byEmail(administratorEmail);
            if (existing == null) {
                insert(administratorEmail, "Local Administrator", password, "ADMIN");
            } else if (!existing.role().equals("ADMIN")) {
                throw new IllegalStateException("The configured administrator email belongs to a regular user");
            } else if (!passwords.matches(password, existing.passwordHash())) {
                db.sql("UPDATE user_account SET password_hash = ? WHERE id = ?")
                        .params(passwords.encode(password), existing.id()).update();
            }
        };
    }

    Profile register(String email, String displayName, String password) {
        if (!isBcryptLength(password)) {
            throw new ResponseStatusException(BAD_REQUEST, "Password must be at most 72 UTF-8 bytes");
        }
        var normalized = normalize(email);
        if (administratorEmail.equals(normalized)) {
            throw new ResponseStatusException(CONFLICT, "Email is already registered");
        }
        return insert(normalized, displayName.strip(), password, "USER").profile();
    }

    Token login(String email, String password) {
        var account = byEmail(normalize(email));
        var hash = account == null ? unknownAccountHash : account.passwordHash();
        if (!isBcryptLength(password) || !passwords.matches(password, hash) || account == null) {
            throw new ResponseStatusException(UNAUTHORIZED, "Invalid email or password");
        }
        var now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(JwtSecurity.ISSUER)
                .audience(List.of(JwtSecurity.AUDIENCE)).subject(account.id().toString())
                .issuedAt(now).expiresAt(now.plus(TOKEN_LIFETIME)).claim("role", account.role()).build();
        var header = JwsHeader.with(MacAlgorithm.HS256).type("JWT").build();
        return new Token(tokens.encode(JwtEncoderParameters.from(header, claims)).getTokenValue(),
                "Bearer", TOKEN_LIFETIME.toSeconds());
    }

    Profile profile(UUID id) {
        return db.sql(SELECT_ACCOUNT + "WHERE id = ?").param(id).query(Account.class).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "User not found")).profile();
    }

    private Account insert(String email, String displayName, String password, String role) {
        var account = new Account(UUID.randomUUID(), email, displayName, passwords.encode(password), role);
        try {
            db.sql("INSERT INTO user_account (id, email, display_name, password_hash, role) VALUES (?, ?, ?, ?, ?)")
                    .params(account.id(), email, displayName, account.passwordHash(), role).update();
        } catch (DuplicateKeyException exception) {
            throw new ResponseStatusException(CONFLICT, "Email is already registered");
        }
        return account;
    }

    private Account byEmail(String email) {
        return db.sql(SELECT_ACCOUNT + "WHERE email = ?").param(email)
                .query(Account.class).optional().orElse(null);
    }

    private static boolean isBcryptLength(String password) {
        return password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }

    private static String normalize(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    record Profile(UUID id, String email, String displayName, String role) {}
    record Token(String accessToken, String tokenType, long expiresIn) {}
    record Account(UUID id, String email, String displayName, String passwordHash, String role) {
        Profile profile() {
            return new Profile(id, email, displayName, role);
        }
    }
}
