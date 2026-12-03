package dev.statehelm.api.demo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Counts RUNNING executions overall and per client (clients are remembered in memory per ARN). */
public class DemoRunningCounter {

    private final JdbcClient jdbc;
    private final Map<String, String> clientByArn = new ConcurrentHashMap<>();

    public DemoRunningCounter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Number of RUNNING executions across all clients. */
    public int runningTotal() {
        return jdbc.sql("SELECT count(*) FROM executions WHERE status = 'RUNNING'").query(Integer.class).single();
    }

    /** RUNNING executions started by the client; forgets finished or purged ones as a side effect. */
    public int runningFor(String client) {
        List<String> arns = new ArrayList<>();
        clientByArn.forEach((arn, c) -> {
            if (c.equals(client)) {
                arns.add(arn);
            }
        });
        if (arns.isEmpty()) {
            return 0;
        }
        List<String> running = jdbc.sql("SELECT arn FROM executions WHERE status = 'RUNNING' AND arn IN (:arns)")
                .param("arns", arns).query(String.class).list();
        Set<String> live = Set.copyOf(running);
        arns.stream().filter(a -> !live.contains(a)).forEach(clientByArn::remove);
        return running.size();
    }

    /** Remembers which client started the execution so it counts against that client's limit. */
    public void record(String executionArn, String client) {
        clientByArn.put(executionArn, client);
    }
}
