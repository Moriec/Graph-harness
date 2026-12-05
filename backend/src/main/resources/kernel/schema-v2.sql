CREATE TABLE graph_presets (
    id TEXT PRIMARY KEY NOT NULL,
    name TEXT NOT NULL,
    builtin INTEGER NOT NULL CHECK (builtin IN (0, 1))
);

CREATE TABLE graph_preset_versions (
    preset_id TEXT NOT NULL REFERENCES graph_presets(id),
    version INTEGER NOT NULL CHECK (version > 0),
    configuration TEXT NOT NULL,
    PRIMARY KEY (preset_id, version)
);

CREATE TABLE graph_preset_create_commands (
    id TEXT PRIMARY KEY NOT NULL,
    fingerprint TEXT NOT NULL,
    result TEXT NOT NULL
);
