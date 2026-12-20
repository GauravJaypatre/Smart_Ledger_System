package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ledger.auth.AuthUser;
import com.example.ledger.auth.JwtService;
import com.example.ledger.auth.Role;
import com.example.ledger.auth.User;

import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** Plain unit test: no Spring context, no Docker. */
class JwtServiceTest {

    private static final String SECRET = "dGVzdC1zZWNyZXQtdGVzdC1zZWNyZXQtdGVzdC0xMjM0NTY3";

    private static User userWithId(long id) {
        User user = new User("alice@test.com", "hash", Role.USER);
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }

    @Test
    void roundTripPreservesIdentityAndRole() {
        JwtService jwt = new JwtService(SECRET, 60);
        AuthUser parsed = jwt.parse(jwt.generate(userWithId(42L)));
        assertThat(parsed.userId()).isEqualTo(42L);
        assertThat(parsed.email()).isEqualTo("alice@test.com");
        assertThat(parsed.role()).isEqualTo(Role.USER);
    }

    @Test
    void tamperedTokenIsRejected() {
        JwtService jwt = new JwtService(SECRET, 60);
        String token = jwt.generate(userWithId(1L));
        // Change the first character of the payload section: the signature can no longer match.
        String[] parts = token.split("\\.");
        String payload = parts[1];
        String tamperedPayload = (payload.charAt(0) == 'A' ? "B" : "A") + payload.substring(1);
        String tampered = parts[0] + "." + tamperedPayload + "." + parts[2];
        assertThatThrownBy(() -> jwt.parse(tampered)).isInstanceOf(JwtException.class);
    }

    @Test
    void tokenSignedWithAnotherKeyIsRejected() {
        String otherSecret = java.util.Base64.getEncoder()
                .encodeToString("another-secret-another-secret-12345".getBytes());
        String token = new JwtService(otherSecret, 60).generate(userWithId(1L));
        JwtService jwt = new JwtService(SECRET, 60);
        assertThatThrownBy(() -> jwt.parse(token)).isInstanceOf(JwtException.class);
    }
}
