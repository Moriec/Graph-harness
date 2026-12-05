CREATE TABLE owner_calendar_drafts (
    id TEXT NOT NULL,
    project_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    agent_id TEXT NOT NULL,
    graph_revision INTEGER NOT NULL,
    calendar_target TEXT NOT NULL,
    expires_at INTEGER NOT NULL,
    input TEXT NOT NULL,
    result TEXT,
    PRIMARY KEY (project_id, id),
    FOREIGN KEY (project_id, session_id) REFERENCES sessions (project_id, id)
);

CREATE INDEX pending_calendar_drafts ON owner_calendar_drafts (project_id, session_id, expires_at)
    WHERE result IS NULL;
