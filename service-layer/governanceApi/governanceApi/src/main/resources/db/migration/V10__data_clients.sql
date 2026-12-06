-- Data clients: service credentials of user projects (e.g. the weather station) that read device data
CREATE TABLE data_clients (
    id                    bigserial PRIMARY KEY,
    client_id             varchar(100) NOT NULL UNIQUE,
    keycloak_internal_id  varchar(64)  NOT NULL,
    service_account_sub   varchar(36)  NOT NULL UNIQUE,
    name                  varchar(100) NOT NULL,
    enabled               boolean      NOT NULL DEFAULT true,
    created_at            timestamptz  NOT NULL,
    created_by_actor_id   varchar(36),
    created_by_username   varchar(150),
    revoked_at            timestamptz,
    revoked_by_actor_id   varchar(36),
    revoked_by_username   varchar(150)
);

-- Scope: the groups each data client may read
CREATE TABLE data_client_groups (
    data_client_id     bigint      NOT NULL REFERENCES data_clients(id) ON DELETE CASCADE,
    group_id           bigint      NOT NULL REFERENCES device_group(id) ON DELETE CASCADE,
    added_at           timestamptz NOT NULL,
    added_by_actor_id  varchar(36),
    added_by_username  varchar(150),
    PRIMARY KEY (data_client_id, group_id)
);

CREATE INDEX idx_data_client_groups_group ON data_client_groups(group_id);
