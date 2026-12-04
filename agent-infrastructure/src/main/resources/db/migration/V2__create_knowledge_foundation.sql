CREATE TABLE app_user (
    id uuid PRIMARY KEY,
    login_subject text NOT NULL UNIQUE CHECK (btrim(login_subject) <> ''),
    display_name text NOT NULL CHECK (btrim(display_name) <> ''),
    team_role text NOT NULL DEFAULT 'MEMBER' CHECK (team_role IN ('MEMBER', 'KNOWLEDGE_ADMIN')),
    enabled boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE knowledge_space (
    id uuid PRIMARY KEY,
    scope text NOT NULL CHECK (scope IN ('GLOBAL', 'PROJECT')),
    project_key text UNIQUE,
    display_name text NOT NULL CHECK (btrim(display_name) <> ''),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (id, scope),
    CHECK ((scope = 'GLOBAL' AND project_key IS NULL)
        OR (scope = 'PROJECT' AND project_key IS NOT NULL AND btrim(project_key) <> ''))
);

CREATE UNIQUE INDEX knowledge_space_single_global_idx
    ON knowledge_space (scope) WHERE scope = 'GLOBAL';

CREATE TABLE project_member (
    space_id uuid NOT NULL,
    space_scope text NOT NULL DEFAULT 'PROJECT' CHECK (space_scope = 'PROJECT'),
    user_id uuid NOT NULL REFERENCES app_user (id),
    role text NOT NULL CHECK (role IN ('VIEWER', 'EDITOR', 'OWNER')),
    enabled boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (space_id, user_id),
    FOREIGN KEY (space_id, space_scope) REFERENCES knowledge_space (id, scope)
);

CREATE INDEX project_member_user_space_idx ON project_member (user_id, space_id) WHERE enabled;

CREATE TABLE knowledge_head (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0)
);

INSERT INTO knowledge_head DEFAULT VALUES;

INSERT INTO knowledge_space (id, scope, display_name)
VALUES ('00000000-0000-0000-0000-000000000001', 'GLOBAL', '团队通用知识');
