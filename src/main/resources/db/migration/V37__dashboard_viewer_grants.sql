-- One entry per authorized repository. Only the provisioning administrator can issue or revoke.
CREATE TABLE dashboard_viewer_grants (
    token_sha256 text NOT NULL CHECK (token_sha256 ~ '^[0-9a-f]{64}$'),
    actor_id bigint NOT NULL CHECK (actor_id > 0),
    installation_id bigint NOT NULL,
    repository_id bigint NOT NULL,
    -- A fixed column allows UPDATE(viewer_role) for SELECT FOR SHARE without grant-edit rights.
    viewer_role text NOT NULL DEFAULT 'VIEWER' CHECK (viewer_role = 'VIEWER'),
    issued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    PRIMARY KEY (token_sha256, installation_id, repository_id),
    FOREIGN KEY (installation_id, repository_id)
        REFERENCES installation_repositories (installation_id, repository_id),
    CHECK (expires_at > issued_at AND expires_at <= issued_at + interval '15 minutes')
);
REVOKE ALL ON dashboard_viewer_grants FROM PUBLIC;
