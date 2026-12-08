package com.cyberacademy.domains.auth.service;

import com.cyberacademy.domains.auth.model.User;
import com.cyberacademy.domains.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "MESSAGING_TEST_DATABASE_URL", matches = ".+")
class PendingRegistrationPostgresTest {
    @Test void schedulerDeletesExpiredSignupAndCascadesItsOtpButKeepsOtherAccountsAndResetCodes() {
        String url = System.getenv("MESSAGING_TEST_DATABASE_URL");
        URI target = URI.create(url.substring("jdbc:".length()));
        if (!Set.of("localhost", "127.0.0.1").contains(target.getHost())
                || !"/messaging_test".equals(target.getPath())) {
            throw new IllegalStateException("Solo se admite messaging_test en localhost.");
        }
        String schema = "signup_test_" + UUID.randomUUID().toString().replace("-", "");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", ""));
        admin.execute("CREATE SCHEMA " + schema);
        var source = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                "postgres", "");
        var db = new JdbcTemplate(source);
        var factory = new LocalContainerEntityManagerFactoryBean();
        try {
            db.execute("CREATE TYPE user_role AS ENUM ('STUDENT','ADMIN')");
            db.execute("CREATE TYPE user_status AS ENUM ('PENDING_VERIFICATION','ACTIVE','SUSPENDED')");
            db.execute("""
                CREATE TABLE users (id UUID PRIMARY KEY, role user_role NOT NULL,
                    status user_status NOT NULL, email_verified BOOLEAN NOT NULL, email_verified_at TIMESTAMPTZ,
                    google_subject TEXT, created_at TIMESTAMPTZ NOT NULL)
                """);
            db.execute("CREATE TABLE email_otps (user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE)");
            db.execute("CREATE TABLE password_reset_codes (user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE)");

            factory.setDataSource(source);
            factory.setPackagesToScan(User.class.getPackageName());
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "none"));
            factory.afterPropertiesSet();
            var emf = factory.getObject();
            var em = SharedEntityManagerCreator.createSharedEntityManager(emf);
            var users = new JpaRepositoryFactory(em).getRepository(UserRepository.class);
            var tx = new TransactionTemplate(new JpaTransactionManager(emf));

            var now = OffsetDateTime.parse("2026-12-08T05:00:00Z");
            var cutoff = now.minusMinutes(15);
            var expired = insert(db, "STUDENT", "PENDING_VERIFICATION", false, null, null, cutoff);
            var fresh = insert(db, "STUDENT", "PENDING_VERIFICATION", false, null, null, cutoff.plusNanos(1_000_000));
            var active = insert(db, "STUDENT", "ACTIVE", true, now.minusDays(2), null, now.minusDays(3));
            var adminUser = insert(db, "ADMIN", "PENDING_VERIFICATION", false, null, null, now.minusDays(3));
            var google = insert(db, "STUDENT", "PENDING_VERIFICATION", false, null, "linked", now.minusDays(3));
            var previouslyVerified = insert(db, "STUDENT", "PENDING_VERIFICATION", false, now.minusDays(2), null, now.minusDays(3));
            db.update("INSERT INTO email_otps VALUES (?), (?)", expired, fresh);
            db.update("INSERT INTO password_reset_codes VALUES (?)", active);

            var cleanup = new PendingRegistrationCleanup(users, Clock.fixed(now.toInstant(), now.getOffset()));
            tx.executeWithoutResult(status -> cleanup.deleteExpiredRegistrations());

            assertEquals(Set.of(fresh, active, adminUser, google, previouslyVerified),
                    Set.copyOf(db.queryForList("SELECT id FROM users", UUID.class)));
            assertEquals(java.util.List.of(fresh), db.queryForList("SELECT user_id FROM email_otps", UUID.class));
            assertEquals(java.util.List.of(active), db.queryForList("SELECT user_id FROM password_reset_codes", UUID.class));
        } finally {
            try { factory.destroy(); } finally { admin.execute("DROP SCHEMA " + schema + " CASCADE"); }
        }
    }

    private static UUID insert(JdbcTemplate db, String role, String status, boolean verified,
                               OffsetDateTime verifiedAt, String google, OffsetDateTime createdAt) {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO users VALUES (?, CAST(? AS user_role), CAST(? AS user_status), ?, ?, ?, ?)",
                id, role, status, verified, verifiedAt, google, createdAt);
        return id;
    }
}
