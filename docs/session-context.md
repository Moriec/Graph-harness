# Session context limits

The Java service caps each serialized gateway request at `HARNESS_CONTEXT_BYTES` (default 131072 bytes). This is an input envelope limit in bytes. Gateway token budgets and output limits remain separate.

When needed the service keeps the current goal, criteria, node instructions and latest exchange, including the IDs of paired tool calls and results. Whole older exchanges can be replaced with attributed excerpts of decisions, questions and sources. Large current tool results can be shortened, keeping the call ID for lookup. If the required prompt and schemas exceed the configured budget the turn ends with `context_too_large` before dispatch.

The full authorized history remains available at the session's `turns/history` endpoint. A `session.context_compacted` event records the request ID, session ID, omitted message count and serialized size. Reproduce the two-JVM test with `python3 scripts/acceptance/session-turn.py backend/target/harness-backend.jar --compact` after packaging.
