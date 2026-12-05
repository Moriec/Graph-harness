# MCP tools for an agent

Set `HARNESS_MCP_CONFIG_FILE` on the Java service to a private JSON file registering each local streamable HTTP server. For example:

```json
{"research":{"url":"http://127.0.0.1:8809/mcp","projects":["PROJECT_ID"]}}
```

Set `mcpRefs: ["research"]` and grant the exact tool name, for example `mcp_research_lookup`, on the agent in that project. The service discovers schemas with the MCP Java SDK, checks current graph grants before calls and closes the client at the end of each turn. The turn journal retains the tool result or failure. Each server runs under its operator’s control on the Java service machine.
