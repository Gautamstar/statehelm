-- Tags on state machines (TagResource, UntagResource, ListTagsForResource and the tags field of
-- CreateStateMachine). Tags die with their state machine row.
CREATE TABLE resource_tags (
    resource_arn TEXT NOT NULL REFERENCES state_machines (arn) ON DELETE CASCADE,
    tag_key      TEXT NOT NULL CHECK (char_length(tag_key) BETWEEN 1 AND 128),
    tag_value    TEXT NOT NULL CHECK (char_length(tag_value) <= 256),
    PRIMARY KEY (resource_arn, tag_key)
);
