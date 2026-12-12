# MCP tools for an agent

> The paths below describe the current Electron client. In [design C](design/concept-c/settings.md), register the server under the project in **Настройки → Серверы MCP** and grant tools in **Агент → Инструменты**.

In Electron, open the project’s **Инструменты → Серверы MCP** and enter a server ID and its streamable HTTP URL, for example `research` and `http://127.0.0.1:8809/mcp`. The ID accepts 1–16 lowercase ASCII letters and digits, starting with a letter. The [service registry](../backend/src/main/java/dev/graphharness/kernel/ProjectMcpRegistry.java) requires HTTP on 127.0.0.1 with an explicit port from 1 through 65535. Credentials, query strings, fragments and paths beginning with a double slash are rejected. The address refers to the Java service machine, including when Electron connects through a tunnel.

Graph Harness initializes the server and reads its tool catalog before saving the project registration in the service database. In the vertex editor, select the server and grant individual tools, then save the vertex. For example, a server ID of `research` and a tool named `lookup` use `mcpRefs: ["research"]` and the exact permission `mcp_research_lookup`.

Service operators can also set `HARNESS_MCP_CONFIG_FILE` to a private JSON file registering endpoints for specific projects:

```json
{"research":{"url":"http://127.0.0.1:8809/mcp","projects":["PROJECT_ID"]}}
```

Project registration, preset reference checks and agent turns use the same registry. The Java service discovers schemas with the MCP Java SDK, checks current graph grants before calls and closes the client at the end of each turn. The turn journal retains the tool result or failure.
