package dev.statehelm.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Appends rows to {@code execution_events}. The id comes from {@code executions.next_event_id},
 * bumped with a row-locking UPDATE, so ids stay dense and ordered even with concurrent writers.
 * Must be called inside the transition transaction.
 */
final class EventWriter {

    private final JdbcClient jdbc;

    EventWriter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Appends one event and returns its id. */
    int append(String executionArn, String type, ObjectNode details) {
        int id = jdbc.sql("UPDATE executions SET next_event_id = next_event_id + 1 WHERE arn = :a RETURNING next_event_id - 1")
                .param("a", executionArn)
                .query(Integer.class)
                .single();
        jdbc.sql("""
                        INSERT INTO execution_events (execution_arn, event_id, previous_event_id, type, details_json)
                        VALUES (:a, :id, :prev, :t, CAST(:d AS jsonb))
                        """)
                .param("a", executionArn)
                .param("id", id)
                .param("prev", id - 1)
                .param("t", type)
                .param("d", Json.write(details))
                .update();
        return id;
    }
}
