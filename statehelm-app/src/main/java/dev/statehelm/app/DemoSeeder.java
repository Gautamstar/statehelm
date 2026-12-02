package dev.statehelm.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.api.demo.DemoSeeds;
import dev.statehelm.api.store.StateMachineStore;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

/** Creates the three example machines at startup when absent (the server port is known by then). */
public class DemoSeeder {

    static final String ROLE_ARN = "arn:aws:iam::123456789012:role/statehelm-demo";
    private static final Logger log = LoggerFactory.getLogger(DemoSeeder.class);

    private final StateMachineStore machines;
    private final IntSupplier port;
    private final String arnPrefix;
    private final ObjectMapper mapper = new ObjectMapper();

    public DemoSeeder(StateMachineStore machines, IntSupplier port, String region) {
        this.arnPrefix = "arn:aws:states:" + region + ":123456789012:stateMachine:";
        this.machines = machines;
        this.port = port;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seed() {
        int actualPort = port.getAsInt();
        if (actualPort <= 0) {
            log.info("No web server port, skipping demo seeding");
            return;
        }
        DemoSeeds.definitions(actualPort).forEach(this::seedOne);
    }

    private void seedOne(String name, String definition) {
        ObjectNode body = mapper.createObjectNode().put("name", name).put("definition", definition)
                .put("roleArn", ROLE_ARN);
        try {
            machines.create(body);
            log.info("Seeded demo state machine {}", name);
        } catch (AwsStepFunctionsException e) {
            if (!"StateMachineAlreadyExists".equals(e.getErrorType())) {
                throw e;
            }
            repointIfPortChanged(name, definition);
        }
    }

    /**
     * Seeded machines embed the app's own port, so a restart on a different port needs them
     * refreshed. This calls the store directly, bypassing the API guard that forbids updates.
     */
    private void repointIfPortChanged(String name, String definition) {
        String arn = arnPrefix + name;
        boolean current = machines.find(arn)
                .map(row -> sameJson(row.definition(), definition)).orElse(true);
        if (!current) {
            machines.update(mapper.createObjectNode().put("stateMachineArn", arn).put("definition", definition));
            log.info("Refreshed demo state machine {}", name);
        }
    }

    private boolean sameJson(String a, String b) {
        try {
            return mapper.readTree(a).equals(mapper.readTree(b));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return false;
        }
    }
}
