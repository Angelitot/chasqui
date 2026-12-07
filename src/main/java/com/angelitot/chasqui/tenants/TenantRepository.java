package com.angelitot.chasqui.tenants;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Acceso a {@code tenants} y {@code api_keys}. Todo SQL parametrizado. */
@Repository
class TenantRepository {

  /** Lo que la autenticación necesita saber de una clave presentada. */
  record KeyAuth(
      UUID tenantId, UUID keyId, String tenantStatus, Instant expiresAt, Instant revokedAt) {}

  private final NamedParameterJdbcTemplate jdbc;

  TenantRepository(NamedParameterJdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  Instant insertTenant(UUID id, String name) {
    return jdbc.queryForObject(
        "INSERT INTO tenants (id, name) VALUES (:id, :name) RETURNING created_at",
        new MapSqlParameterSource("id", id).addValue("name", name),
        (rs, i) -> rs.getTimestamp("created_at").toInstant());
  }

  Instant insertApiKey(
      UUID tenantId, UUID id, String name, byte[] keyHash, String keyHint, Instant expiresAt) {
    return jdbc.queryForObject(
        """
        INSERT INTO api_keys (tenant_id, id, name, key_hash, key_hint, expires_at)
        VALUES (:tenant_id, :id, :name, :key_hash, :key_hint, :expires_at)
        RETURNING created_at
        """,
        new MapSqlParameterSource("tenant_id", tenantId)
            .addValue("id", id)
            .addValue("name", name)
            .addValue("key_hash", keyHash)
            .addValue("key_hint", keyHint)
            .addValue("expires_at", expiresAt == null ? null : Timestamp.from(expiresAt)),
        (rs, i) -> rs.getTimestamp("created_at").toInstant());
  }

  Optional<KeyAuth> findByKeyHash(byte[] keyHash) {
    List<KeyAuth> rows =
        jdbc.query(
            """
            SELECT k.tenant_id, k.id, t.status, k.expires_at, k.revoked_at
            FROM api_keys k
            JOIN tenants t ON t.id = k.tenant_id
            WHERE k.key_hash = :key_hash
            """,
            new MapSqlParameterSource("key_hash", keyHash),
            (rs, i) ->
                new KeyAuth(
                    rs.getObject("tenant_id", UUID.class),
                    rs.getObject("id", UUID.class),
                    rs.getString("status"),
                    toInstant(rs.getTimestamp("expires_at")),
                    toInstant(rs.getTimestamp("revoked_at"))));
    return rows.stream().findFirst();
  }

  /** Bloquea la fila del tenant hasta el fin de la transacción; vacío si no existe. */
  Optional<String> lockTenantStatus(UUID tenantId) {
    return jdbc
        .query(
            "SELECT status FROM tenants WHERE id = :id FOR UPDATE",
            new MapSqlParameterSource("id", tenantId),
            (rs, i) -> rs.getString("status"))
        .stream()
        .findFirst();
  }

  int countActiveKeys(UUID tenantId) {
    Integer count =
        jdbc.queryForObject(
            """
            SELECT count(*) FROM api_keys
            WHERE tenant_id = :tenant_id AND revoked_at IS NULL
              AND (expires_at IS NULL OR expires_at > now())
            """,
            new MapSqlParameterSource("tenant_id", tenantId),
            Integer.class);
    return count == null ? 0 : count;
  }

  private static Instant toInstant(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toInstant();
  }
}
