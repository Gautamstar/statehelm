package dev.statehelm.api.demo;

import java.util.Map;
import java.util.Set;

/** The three example state machines seeded in demo mode; they use only the built-in demo endpoints. */
public final class DemoSeeds {

    public static final String LINEAR = "demo-linear";
    public static final String CHOICE = "demo-choice";
    public static final String PARALLEL_CATCH = "demo-parallel-catch";
    public static final Set<String> NAMES = Set.of(LINEAR, CHOICE, PARALLEL_CATCH);

    private DemoSeeds() {}

    /** True when the ARN names one of the seeded machines (the name is the last ARN segment). */
    public static boolean isSeededArn(String arn) {
        if (arn == null) {
            return false;
        }
        return NAMES.contains(arn.substring(arn.lastIndexOf(':') + 1));
    }

    /** Definitions by machine name, targeting the app's own loopback endpoints on {@code port}. */
    public static Map<String, String> definitions(int port) {
        String base = "http://127.0.0.1:" + port + "/demo";
        return Map.of(
                LINEAR, """
                        {"Comment":"Pass, two demo tasks, done","StartAt":"Prepare","TimeoutSeconds":60,"States":{
                         "Prepare":{"Type":"Pass","Result":{"greeting":"hello"},"ResultPath":"$.prepared","Next":"Echo"},
                         "Echo":{"Type":"Task","Resource":"%1$s/echo","ResultPath":"$.echo","Next":"Delay"},
                         "Delay":{"Type":"Task","Resource":"%1$s/delay/400","ResultPath":"$.delay","Next":"Done"},
                         "Done":{"Type":"Succeed"}}}
                        """.formatted(base),
                CHOICE, """
                        {"Comment":"Branches on $.amount (try 50 and 500)","StartAt":"Check","TimeoutSeconds":60,"States":{
                         "Check":{"Type":"Choice","Choices":[
                           {"Variable":"$.amount","NumericGreaterThanEquals":100,"Next":"Large"}],"Default":"Small"},
                         "Large":{"Type":"Task","Resource":"%1$s/delay/600","ResultPath":"$.review","Next":"Done"},
                         "Small":{"Type":"Task","Resource":"%1$s/echo","ResultPath":"$.approval","Next":"Done"},
                         "Done":{"Type":"Succeed"}}}
                        """.formatted(base),
                PARALLEL_CATCH, """
                        {"Comment":"Two branches, one fails and is caught","StartAt":"Fan","TimeoutSeconds":60,"States":{
                         "Fan":{"Type":"Parallel","Branches":[
                           {"StartAt":"Fast","States":{"Fast":{"Type":"Task","Resource":"%1$s/echo","End":true}}},
                           {"StartAt":"Boom","States":{"Boom":{"Type":"Task","Resource":"%1$s/fail","End":true}}}],
                          "Catch":[{"ErrorEquals":["States.ALL"],"ResultPath":"$.error","Next":"Recovered"}],
                          "Next":"Done"},
                         "Recovered":{"Type":"Pass","Result":"recovered","ResultPath":"$.status","Next":"Done"},
                         "Done":{"Type":"Succeed"}}}
                        """.formatted(base));
    }
}
