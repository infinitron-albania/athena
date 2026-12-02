-- ATHENA's own schema. Flyway runs with schemas = athena and its own history table, so these versions never clash
-- with the host application's migrations.

CREATE TABLE incident (
    id                 uuid PRIMARY KEY,
    kind               text NOT NULL,          -- RATE_LIMIT, LOGIN_LOCKOUT, APP_LIMIT, or a host's own kind
    rule               text NOT NULL,
    key_type           text NOT NULL,          -- IP or USER
    key                text NOT NULL,          -- what the limit counted: an IP network, a user id, an email
    ip                 inet,
    user_id            text,
    method             text,
    path               text,
    reason             text NOT NULL,
    first_seen         timestamptz NOT NULL,
    last_seen          timestamptz NOT NULL,
    closed_at          timestamptz,
    count              bigint NOT NULL,        -- every event, observed ones included
    observed_count     bigint NOT NULL DEFAULT 0,
    blocked_until      timestamptz,            -- when the block lifts on its own; set to the unblock time by an admin
    unblocked_at       timestamptz,
    unblocked_by       text,
    details            jsonb NOT NULL DEFAULT '{}',
    country_code       text,
    country            text,
    region             text,
    city               text,
    latitude           double precision,
    longitude          double precision,
    accuracy_radius_km int,
    asn                bigint,
    as_org             text,
    geo_db_date        date
);
CREATE INDEX incident_last_seen_idx ON incident (last_seen DESC);
CREATE INDEX incident_kind_rule_idx ON incident (kind, rule, last_seen DESC);
CREATE INDEX incident_country_idx ON incident (country_code, last_seen DESC);
CREATE INDEX incident_open_idx ON incident (blocked_until) WHERE closed_at IS NULL;

-- How close real users come to each limit, per rule per hour.
CREATE TABLE limit_usage (
    rule         text NOT NULL,
    hour         timestamptz NOT NULL,
    peak_ratio   double precision NOT NULL,
    keys_over_80 bigint NOT NULL,
    would_block  bigint NOT NULL,
    blocked      bigint NOT NULL,
    PRIMARY KEY (rule, hour)
);

-- Events ATHENA had to drop because its buffer was full.
CREATE TABLE health (
    hour    timestamptz PRIMARY KEY,
    dropped bigint NOT NULL DEFAULT 0
);
