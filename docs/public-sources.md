# Read-only research tools

In Electron open **Граф → Настройки вершины → Поиск и внешние источники**. Each checkbox grants one tool to that agent. Save the vertex after changing a grant.

| Tool | Input | Result |
| --- | --- | --- |
| `web_search` | `query` | Up to six titles and HTTP(S) links from Bing RSS. An empty feed and an unavailable provider have distinct statuses. |
| `github_read` | `url` | Title, repository, status and canonical URL for an issue or PR in the project's selected repository. |
| `market_compare` | `query` | US digital PC game listings on Steam and GOG with price in USD, link and retrieval time. Exact title matches appear in `offers`, related listings in `candidates`. Both storefronts report their own status. |

To enable GitHub reads, set `HARNESS_GITHUB_REPOS_FILE` to an operator-owned JSON file mapping project IDs to `owner/repository`. Public repositories work anonymously. For authorized private repositories, supply a read-only token through `HARNESS_GITHUB_READ_TOKEN` to the Java service. The client sends it only to the GitHub API and declines redirects.

Run `HARNESS_PUBLIC_LIVE=1 mvn -f backend/pom.xml -Dtest=PublicSourcesTest test` to replay the live session checks. The default tests use deterministic provider replies.

For a shopping task, ask the agent to search for part of a title, such as **Stardew**, and then compare **Stardew Valley**. A partial title can return candidates from both sources even when there are no exact offers. Compare the same title, region, currency and edition. Bundles, platforms and entitlements can differ. If a storefront is unavailable, the agent can still show the other storefront's listings.

## Проверка проектного навыка и двух MCP на одной вершине

В сессии поручения инструмент `file_read` возвращает содержимое файла и выбранных для вершины навыков. Для проверки запустите Graph Harness на этом компьютере с подключённой моделью `gpt-6-luna` через ChatGPT Plus. Понадобятся Python 3, Git, работающий Docker и закреплённый Python-образ файлового исполнителя. [WorkspaceTools.java](../backend/src/main/java/dev/graphharness/sandbox/WorkspaceTools.java)

Из корня репозитория выполните команду, указав каталог профиля запущенной службы с файлами `service.port` и `client-token`. В примере указан стандартный путь для macOS.

```sh
python3 integrations/public-sources/skill_mcp_acceptance.py --profile "$HOME/Library/Application Support/Graph Harness"
```

Сценарий создаёт временный Git-проект, регистрирует два локальных HTTP MCP-сервера и выдаёт одной вершине права на чтение файла и вызов `lookup` каждого сервера. Модель читает `README.md`, получает код выпуска из выбранного `release-check/SKILL.md` и использует его для обоих вызовов в одном сообщении. Проверка сверяет аргументы, идентификаторы вызовов и наличие обеих полученных меток в финальном ответе. Лимит поручения — четыре обращения к модели. После прогона серверы останавливаются, временный репозиторий удаляется, служба убирает тестовый проект из списка. История поручения остаётся в базе службы.
