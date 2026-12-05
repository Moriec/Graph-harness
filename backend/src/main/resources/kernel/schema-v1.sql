CREATE TABLE projects (
    id TEXT PRIMARY KEY NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('repository', 'personal')),
    directory TEXT UNIQUE,
    content TEXT NOT NULL,
    CHECK ((kind = 'repository' AND directory IS NOT NULL) OR (kind = 'personal' AND directory IS NULL))
);
CREATE UNIQUE INDEX one_personal_project ON projects(kind) WHERE kind = 'personal';

CREATE TABLE graphs (
    project_id TEXT NOT NULL REFERENCES projects(id),
    revision INTEGER NOT NULL CHECK (revision >= 0),
    content TEXT NOT NULL,
    PRIMARY KEY (project_id, revision)
);

CREATE TABLE runs (
    project_id TEXT NOT NULL,
    id TEXT NOT NULL,
    graph_revision INTEGER NOT NULL,
    content TEXT NOT NULL,
    PRIMARY KEY (project_id, id),
    FOREIGN KEY (project_id, graph_revision) REFERENCES graphs(project_id, revision)
);

CREATE TABLE sessions (
    project_id TEXT NOT NULL REFERENCES projects(id),
    id TEXT NOT NULL,
    run_id TEXT,
    content TEXT NOT NULL,
    PRIMARY KEY (project_id, id),
    FOREIGN KEY (project_id, run_id) REFERENCES runs(project_id, id)
);

CREATE TABLE messages (
    sequence INTEGER PRIMARY KEY,
    project_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    content TEXT NOT NULL,
    FOREIGN KEY (project_id, session_id) REFERENCES sessions(project_id, id)
);
CREATE INDEX session_messages ON messages(project_id, session_id, sequence);

CREATE TABLE commands (
    project_id TEXT NOT NULL REFERENCES projects(id),
    id TEXT NOT NULL,
    operation TEXT NOT NULL,
    fingerprint TEXT NOT NULL,
    result TEXT NOT NULL,
    PRIMARY KEY (project_id, id)
);

CREATE TABLE events (
    sequence INTEGER PRIMARY KEY AUTOINCREMENT,
    project_id TEXT NOT NULL REFERENCES projects(id),
    type TEXT NOT NULL,
    content TEXT NOT NULL
);
CREATE INDEX project_events ON events(project_id, sequence);

CREATE TABLE agent_layout (
    project_id TEXT NOT NULL REFERENCES projects(id),
    agent_id TEXT NOT NULL,
    x REAL NOT NULL,
    y REAL NOT NULL,
    PRIMARY KEY (project_id, agent_id)
);
