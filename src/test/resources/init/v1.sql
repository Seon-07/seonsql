-- schema v1; a semicolon inside a comment does not split
CREATE TABLE member (
    id BIGINT PRIMARY KEY,
    name VARCHAR(50) NOT NULL -- trailing comment; still the same statement
);

CREATE TABLE note (
    id BIGINT PRIMARY KEY,
    member_id BIGINT NOT NULL,
    body VARCHAR(200)
);
CREATE INDEX idx_note_member ON note (member_id);

INSERT INTO member (id, name) VALUES (1, 'semi;colon -- not a comment');
;
-- a piece holding only comments is skipped;
