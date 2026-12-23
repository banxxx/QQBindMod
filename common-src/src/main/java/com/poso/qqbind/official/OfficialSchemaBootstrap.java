package com.poso.qqbind.official;

import com.google.gson.*;
import java.sql.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** First-use schema initialization on its own connection, never in a binding transaction.
 * Only missing official tables are created. Existing definitions are never migrated.
 */
final class OfficialSchemaBootstrap {
    private static final Logger LOGGER = LoggerFactory.getLogger(OfficialSchemaBootstrap.class);
    static final Map<String,String> CREATE = definitions();
    private final OfficialJdbcCenter.Connections connections;
    private final BooleanSupplier active;
    private final boolean createMissing;
    private boolean ready;

    OfficialSchemaBootstrap(OfficialJdbcCenter.Connections connections, BooleanSupplier active, boolean createMissing) {
        this.connections=Objects.requireNonNull(connections);
        this.active=Objects.requireNonNull(active);
        this.createMissing=createMissing;
    }
    private void requireActive() {
        if (!active.getAsBoolean()) throw new OfficialException("NOT_SUPPORTED");
    }
    synchronized void ensureReady() {
        requireActive();
        if (ready) return;
        Connection connection=null;
        try {
            connection=connections.open();
            JsonArray session=OfficialCenterSchema.rows(connection,OfficialCenterSchema.SESSION_SQL,1);
            if (session.size()!=1) throw new OfficialException("SCHEMA_MISMATCH");
            JsonArray tables=OfficialCenterSchema.rows(connection,OfficialCenterSchema.TABLE_SQL,2);
            OfficialCenterSchema.validateExisting(tables,
                    OfficialCenterSchema.rows(connection,OfficialCenterSchema.COLUMN_SQL,40),
                    OfficialCenterSchema.rows(connection,OfficialCenterSchema.INDEX_SQL,200),session.get(0).getAsJsonObject());
            Set<String> missing=new LinkedHashSet<>(CREATE.keySet());
            for (JsonElement table : tables) missing.remove(table.getAsJsonObject().get("table_name").getAsString());
            if (!missing.isEmpty() && !createMissing) {
                LOGGER.warn("官方中心库缺少表 {}。当前 allowCenterSync=false，请由可写官方服初始化，或由管理员执行 sql/qq_official_v1.sql。",missing);
                throw new OfficialException("SCHEMA_MISMATCH");
            }
            for (String table : missing) {
                requireActive();
                try (Statement statement=connection.createStatement()) {
                    statement.setQueryTimeout(5);
                    statement.execute(CREATE.get(table));
                }
            }
            // IF NOT EXISTS also tolerates simultaneous first boots. Validate the
            // actual result so a concurrent incompatible CREATE cannot pass.
            requireActive();
            OfficialCenterSchema.inspect(connection);
            requireActive(); ready=true;
            if (!missing.isEmpty()) LOGGER.info("官方中心库初始化完成，已检查并创建缺少的表: {}",missing);
        } catch (SQLException e) {
            LOGGER.warn("官方中心库初始化失败: SQLState={} code={}。缺表时需要 CREATE 权限；也可由管理员执行 sql/qq_official_v1.sql 后重试。",
                    e.getSQLState(),e.getErrorCode());
            throw OfficialJdbcTransactions.sqlError(e);
        } finally {
            // MySQL/TiDB DDL commits implicitly. This connection has no user DML;
            // a partial installation can safely resume on the next attempt.
            if (connection!=null) try { connection.rollback(); } catch (SQLException ignored) { }
            OfficialJdbcConnections.close(connection);
        }
    }

    private static Map<String,String> definitions() {
        Map<String,String> result=new LinkedHashMap<>();
        result.put("bindings_qqofficial", """
            CREATE TABLE IF NOT EXISTS bindings_qqofficial (
                id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
                environment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                group_id VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
                game_key VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                game_id VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
                qq VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
                state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                revision BIGINT UNSIGNED NOT NULL,
                last_operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                bind_time DATETIME(6) NOT NULL,
                updated_at DATETIME(6) NOT NULL,
                PRIMARY KEY (id),
                UNIQUE KEY uq_official_game (environment_id, group_id, game_key),
                KEY ix_official_user (environment_id, group_id, qq, state)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
            """);
        result.put("bindings_qqofficial_ops", """
            CREATE TABLE IF NOT EXISTS bindings_qqofficial_ops (
                operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                environment_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                group_id VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
                request_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                actor_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                actor_id VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
                target_user_id VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
                original_server_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                token_generation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                reservation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                policy_revision BIGINT UNSIGNED NOT NULL,
                intent JSON NOT NULL,
                nickname_basis JSON NULL,
                state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                result_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
                effects JSON NOT NULL,
                followup JSON NOT NULL,
                next_attempt_at DATETIME(6) NULL,
                created_at DATETIME(6) NOT NULL,
                updated_at DATETIME(6) NOT NULL,
                PRIMARY KEY (operation_id),
                UNIQUE KEY uq_official_request (environment_id, request_key),
                UNIQUE KEY uq_official_token (environment_id, original_server_id, token_generation),
                KEY ix_official_pending (environment_id, state, next_attempt_at),
                KEY ix_official_actor (environment_id, group_id, actor_id, created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
            """);
        return Collections.unmodifiableMap(result);
    }
}
