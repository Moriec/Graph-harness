CREATE TABLE IF NOT EXISTS owner_calendar_connection (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    sealed_credentials BLOB NOT NULL
);
