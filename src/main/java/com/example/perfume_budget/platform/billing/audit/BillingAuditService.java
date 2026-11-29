package com.example.perfume_budget.platform.billing.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/**
 * Writer of {@code master.billing_audit_log} (billing.md 17.5). It always joins the caller's transaction (MANDATORY): an
 * audit row can never exist without the change it describes, nor the change without the row. {@code before} / {@code after}
 * carry only the changed fields and NEVER a secret, an authorization code, a webhook body or a provider message.
 */
@Service
public class BillingAuditService {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;

    public BillingAuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void write(BillingActor actor, Long tenantId, String tenantSlug, String action, String reference, String reason,
                      Map<String, Object> before, Map<String, Object> after) {
        jdbc.update("INSERT INTO master.billing_audit_log (actor_type, actor_id, actor_email, tenant_id, tenant_slug, action, reference, "
                        + "reason, before_state, after_state) VALUES (?,?,?,?,?,?,?,?,?::jsonb,?::jsonb)",
                actor.type(), actor.id(), actor.email(), tenantId, tenantSlug, action, reference, reason,
                before == null ? null : json(before), after == null ? null : json(after));
    }

    private static String json(Map<String, Object> m) {
        ObjectNode n = JSON.createObjectNode();
        m.forEach((k, v) -> n.set(k, JSON.valueToTree(v)));
        return n.toString();
    }

    /** Test / console helper: parse a stored JSON column. */
    public static JsonNode parse(String s) {
        try {
            return s == null ? null : JSON.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static ArrayNode array() {
        return JSON.createArrayNode();
    }
}
