package dev.statehelm.api.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Tags on state machines: TagResource, UntagResource and ListTagsForResource.
 * Limits follow the public API: at most 50 tags per resource, keys of 1 to 128 characters, values of 0 to 256
 * characters, and no keys starting with {@code aws:}.
 */
public class TagStore {

    /** Maximum number of tags on one resource. */
    public static final int MAX_TAGS = 50;
    private static final int MAX_KEY = 128;
    private static final int MAX_VALUE = 256;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final ArnSupport arns;

    public TagStore(JdbcClient jdbc, TransactionTemplate tx, ObjectMapper mapper, ArnSupport arns) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
        this.arns = arns;
    }

    /** ListTagsForResource: returns the tags of a state machine, ordered by key. */
    public JsonNode list(JsonNode body) {
        String arn = requireResource(body);
        boolean exists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM state_machines WHERE arn = :arn)")
                .param("arn", arn).query(Boolean.class).single();
        if (!exists) {
            throw notFound(arn);
        }
        ObjectNode out = mapper.createObjectNode();
        ArrayNode arr = out.putArray("tags");
        jdbc.sql("SELECT tag_key, tag_value FROM resource_tags WHERE resource_arn = :arn ORDER BY tag_key")
                .param("arn", arn).query((rs, i) -> mapper.createObjectNode()
                        .put("key", rs.getString("tag_key")).put("value", rs.getString("tag_value")))
                .list().forEach(arr::add);
        return out;
    }

    /**
     * TagResource: adds tags and overwrites the value of keys that already exist. Either every tag in the
     * request is applied or none is (TooManyTags and ValidationException leave the existing tags untouched).
     */
    public JsonNode tag(JsonNode body) {
        String arn = requireResource(body);
        Map<String, String> tags = parseTags(body.get("tags"), true);
        tx.executeWithoutResult(s -> {
            lockExisting(arn);
            putAll(arn, tags);
        });
        return mapper.createObjectNode();
    }

    /** UntagResource: removes the given keys; keys that are not present are ignored. */
    public JsonNode untag(JsonNode body) {
        String arn = requireResource(body);
        List<String> keys = parseKeys(body.get("tagKeys"));
        tx.executeWithoutResult(s -> {
            lockExisting(arn);
            keys.forEach(k -> jdbc.sql("DELETE FROM resource_tags WHERE resource_arn = :arn AND tag_key = :k")
                    .param("arn", arn).param("k", k).update());
        });
        return mapper.createObjectNode();
    }

    /** Stores the tags of a new machine inside the caller's transaction, after the machine row exists. */
    void insertForNewMachine(String arn, JsonNode tagsNode) {
        putAll(arn, parseTags(tagsNode, false));
    }

    /** Validates a tag list up front so CreateStateMachine can fail before it writes anything. */
    void validate(JsonNode tagsNode) {
        parseTags(tagsNode, false);
    }

    private void putAll(String arn, Map<String, String> tags) {
        tags.forEach((k, v) -> jdbc.sql("""
                INSERT INTO resource_tags (resource_arn, tag_key, tag_value) VALUES (:arn, :k, :v)
                ON CONFLICT (resource_arn, tag_key) DO UPDATE SET tag_value = EXCLUDED.tag_value
                """).param("arn", arn).param("k", k).param("v", v).update());
        int total = jdbc.sql("SELECT count(*) FROM resource_tags WHERE resource_arn = :arn")
                .param("arn", arn).query(Integer.class).single();
        if (total > MAX_TAGS) {
            throw AwsStepFunctionsException.tooManyTags("Too many tags: a resource can have at most " + MAX_TAGS
                    + " tags, this request would leave " + total);
        }
    }

    private String requireResource(JsonNode body) {
        String arn = Json.requiredText(body, "resourceArn");
        arns.requireStateMachineArn(arn);
        return arn;
    }

    private void lockExisting(String arn) {
        jdbc.sql("SELECT arn FROM state_machines WHERE arn = :arn FOR UPDATE").param("arn", arn)
                .query(String.class).optional().orElseThrow(() -> notFound(arn));
    }

    private static AwsStepFunctionsException notFound(String arn) {
        return AwsStepFunctionsException.resourceNotFound("Resource not found: '" + arn + "'");
    }

    private static Map<String, String> parseTags(JsonNode node, boolean required) {
        Map<String, String> out = new LinkedHashMap<>();
        if (node == null || node.isNull()) {
            if (required) {
                throw missing("tags");
            }
            return out;
        }
        if (!node.isArray()) {
            throw AwsStepFunctionsException.validationException("Value at 'tags' must be a list of key/value tags");
        }
        if (node.size() > MAX_TAGS) {
            throw AwsStepFunctionsException.tooManyTags("Too many tags: at most " + MAX_TAGS + " per request");
        }
        for (JsonNode t : node) {
            String key = checkKey(t.path("key").isTextual() ? t.get("key").asText() : null);
            String value = t.path("value").isTextual() ? t.get("value").asText() : "";
            if (value.length() > MAX_VALUE) {
                throw AwsStepFunctionsException.validationException(
                        "Value at 'tags.value' failed to satisfy constraint: Member must have length less than or "
                                + "equal to " + MAX_VALUE);
            }
            if (out.put(key, value) != null) {
                throw AwsStepFunctionsException.validationException("Duplicate tag key: '" + key + "'");
            }
        }
        return out;
    }

    private static List<String> parseKeys(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw missing("tagKeys");
        }
        if (node.size() > MAX_TAGS) {
            throw AwsStepFunctionsException.validationException(
                    "Value at 'tagKeys' failed to satisfy constraint: Member must have length less than or equal to "
                            + MAX_TAGS);
        }
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        node.forEach(k -> keys.add(checkKey(k.isTextual() ? k.asText() : null)));
        return List.copyOf(keys);
    }

    private static String checkKey(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY) {
            throw AwsStepFunctionsException.validationException(
                    "Value at 'tags.key' failed to satisfy constraint: Member must have length between 1 and "
                            + MAX_KEY);
        }
        if (key.toLowerCase().startsWith("aws:")) {
            throw AwsStepFunctionsException.validationException(
                    "Invalid tag key '" + key + "': keys starting with 'aws:' are reserved");
        }
        return key;
    }

    private static AwsStepFunctionsException missing(String field) {
        return AwsStepFunctionsException.validationException(
                "1 validation error detected: Value null at '" + field + "' failed to satisfy constraint: "
                        + "Member must not be null");
    }
}
