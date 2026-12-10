package example;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolContract;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.ai.integration.api.AiToolRegistration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "example.retention-enabled", havingValue = "true")
class HeaderRetention {
    static final String COMM = "demo.comm.events";
    static final String DLQ = "demo.dlq.entries";
    private static final Map<String, String> PERMISSIONS = Map.of(COMM, "DEMO_READ", DLQ, "DEMO_INCIDENT_READ");
    // 3.10 contract-header.json의 도구 계약 정본과 같은 바이트여야 한다.
    static AiToolContract contract(String tool) {
        return new AiToolContract("resource:string,from:instant,to:instant", "observedAt:instant,summary:string", Set.of(PERMISSIONS.get(tool)));
    }
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Bean(destroyMethod = "close")
    HikariDataSource retentionDataSource(@Value("${spring.datasource.url}") String url,
            @Value("${spring.datasource.username}") String user, @Value("${spring.datasource.password}") String password) {
        var dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(url);
        dataSource.setUsername(user);
        dataSource.setPassword(password);
        dataSource.setMaximumPoolSize(4);
        dataSource.setMinimumIdle(0);
        return dataSource;
    }

    @Bean RetentionStore exampleRetentionStore(DataSource retentionDataSource) { return new RetentionStore(retentionDataSource); }
    @Bean AiToolRegistration exampleCommunication(RetentionStore store) { return AiToolRegistration.of(COMM, contract(COMM), store::read); }
    @Bean AiToolRegistration exampleDeadLetter(RetentionStore store) { return AiToolRegistration.of(DLQ, contract(DLQ), store::read); }

    static final class RetentionStore implements AiAccessDecisionProvider {
        private final JdbcTemplate jdbc;
        private final TransactionTemplate transactions;

        RetentionStore(DataSource dataSource) {
            jdbc = new JdbcTemplate(dataSource);
            transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
            transactions.setTimeout(5);
        }

        Set<String> permissions(String subject) {
            return Set.copyOf(jdbc.queryForList("""
                    SELECT permission FROM header_ai_permission WHERE subject = ?
                    """, String.class, subject));
        }

        @Override public Decision decide(Request request) {
            return Objects.requireNonNull(transactions.execute(status -> {
                long revision = lock();
                UUID id = UUID.randomUUID();
                if (!Instant.now().isBefore(request.expiresAt())) {
                    return new Decision(Collections.nCopies(request.scopes().size(), Verdict.DENY), revision, id);
                }
                Set<String> current = permissions(request.subject());
                var verdicts = new ArrayList<Verdict>();
                for (Scope scope : request.scopes()) {
                    boolean allowed = current.containsAll(scope.requiredPermissions())
                            && request.permissions().containsAll(scope.requiredPermissions())
                            && resource(scope.toolId(), scope.resourceId())
                            && (scope.rowId() == null || row(scope));
                    verdicts.add(allowed ? Verdict.ALLOW : Verdict.DENY);
                }
                // 송신 승인은 모든 범위가 ALLOW일 때만 원장에 남긴다. 기록 실패는 예외로 알려 스타터가 전체 UNKNOWN으로 닫는다.
                if (request.purpose().sends() && !verdicts.contains(Verdict.DENY) && jdbc.update("""
                        INSERT INTO header_ai_approval(decision_id, system_id, subject, job_id, purpose, boundary_id,
                            attempt, expires_at, policy_revision, permission_digest, input_digest, scopes)
                        SELECT ?,?,?,?,?,?,?,?,?,?,?,CAST(? AS jsonb) WHERE clock_timestamp() < ?
                        ON CONFLICT DO NOTHING
                        """, id, request.systemId(), request.subject(), request.jobId(), request.purpose().name(),
                        request.boundaryId(), request.attempt(), time(request.expiresAt()),
                        revision, request.permissionDigest(), request.inputDigest(), JSON.writeValueAsString(request.scopes()),
                        time(request.expiresAt())) != 1) throw new IllegalStateException("송신 승인 원장을 기록하지 못했습니다.");
                return new Decision(verdicts, revision, id);
            }));
        }

        @Override public boolean consumeQuery(QueryUse use) {
            Object resource = use.arguments().get("resource");
            if (!(resource instanceof String name)) return false;
            return Boolean.TRUE.equals(transactions.execute(status -> {
                lock();
                return jdbc.update("""
                        INSERT INTO header_ai_consumption(decision_id)
                        SELECT a.decision_id FROM header_ai_approval a
                        WHERE a.decision_id = ? AND a.system_id = ? AND a.subject = ? AND a.job_id = ?
                          AND a.permission_digest = ? AND a.input_digest = ? AND a.purpose = 'QUERY_SEND'
                          AND a.scopes->0->>'contractDigest' = ? AND a.scopes->0->>'toolId' = ? AND a.scopes->0->>'resourceId' = ?
                          AND clock_timestamp() < a.expires_at
                        ON CONFLICT DO NOTHING
                        """, use.decisionId(), use.systemId(), use.subject(), use.jobId(),
                        use.permissionDigest(), use.inputDigest(), use.contractDigest(), use.toolId(), name) == 1;
            }));
        }

        AiToolResult read(AiToolCall call) {
            if (!call.arguments().keySet().equals(Set.of("resource", "from", "to"))
                    || !(call.arguments().get("resource") instanceof String resource)
                    || !(call.arguments().get("from") instanceof String fromText)
                    || !(call.arguments().get("to") instanceof String toText)
                    || call.targets().stream().anyMatch(t -> !t.ref().equals(resource))) return failure(AiToolResult.Status.FAILED);
            final Instant from;
            final Instant to;
            try { from = Instant.parse(fromText); to = Instant.parse(toText); }
            catch (java.time.DateTimeException invalid) { return failure(AiToolResult.Status.FAILED); }
            if (!from.isBefore(to)) return failure(AiToolResult.Status.FAILED);
            return transactions.execute(status -> {
                lock();
                var required = Set.of(PERMISSIONS.get(call.toolId()));
                if (!call.permissionCodes().containsAll(required) || !permissions(call.subject()).containsAll(required)
                        || !resource(call.toolId(), resource)) return failure(AiToolResult.Status.DENIED);
                boolean complete = Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM header_retention_span WHERE tool_id = ? AND resource_id = ?
                          AND retained_from <= ? AND retained_to >= ?)
                        """, Boolean.class, call.toolId(), resource, time(from), time(to)));
                if (!complete) {
                    var range = new AiToolResult.TimeRange(from, to);
                    return new AiToolResult(AiToolResult.Status.PARTIAL, List.of(), List.of("retention"),
                            List.of(AiToolResult.Warning.RETENTION_UNVERIFIED),
                            new AiToolResult.RetentionMeta(List.of(), List.of(range)));
                }
                var items = jdbc.query("""
                        SELECT row_id, observed_at, summary FROM header_evidence
                        WHERE tool_id = ? AND resource_id = ? AND observed_at >= ? AND observed_at < ?
                        ORDER BY observed_at, row_id LIMIT 101
                        """, (row, index) -> {
                    Instant observed = row.getObject("observed_at", OffsetDateTime.class).toInstant();
                    return new AiToolItem(row.getString("row_id"), "보존 구간 자료",
                            Map.of("observedAt", observed.toString(), "summary", row.getString("summary")), observed);
                }, call.toolId(), resource, time(from), time(to));
                return new AiToolResult(items.isEmpty() ? AiToolResult.Status.EMPTY : AiToolResult.Status.SUCCESS, items,
                        List.of(), List.of(), new AiToolResult.RetentionMeta(List.of(), List.of()));
            });
        }

        private boolean resource(String tool, String resource) {
            return Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM header_retention_span WHERE tool_id = ? AND resource_id = ?)
                    """, Boolean.class, tool, resource));
        }
        private boolean row(Scope scope) {
            return (scope.fieldId() == null || Set.of("observedAt", "summary").contains(scope.fieldId()))
                    && Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM header_evidence WHERE tool_id = ? AND resource_id = ? AND row_id = ?)
                    """, Boolean.class, scope.toolId(), scope.resourceId(), scope.rowId()));
        }
        private long lock() {
            return Objects.requireNonNull(jdbc.queryForObject("SELECT revision FROM header_ai_policy FOR UPDATE", Long.class));
        }
        private static AiToolResult failure(AiToolResult.Status status) {
            return new AiToolResult(status, List.of(), List.of(), List.of(), new AiToolResult.RetentionMeta(List.of(), List.of()));
        }
        private static OffsetDateTime time(Instant instant) { return instant.atOffset(ZoneOffset.UTC); }
    }
}
