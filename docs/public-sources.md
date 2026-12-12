# Read-only research tools

> The menu paths below describe the current Electron client. In the [target agent profile](design/concept-c/agents.md), external sources appear under **Инструменты**. The [target settings](design/concept-c/settings.md) keep skills scoped to the project.

In Electron open **Граф → Настройки вершины → Поиск и внешние источники**. Each checkbox grants one tool to that agent. Save the vertex after changing a grant.

| Tool | Input | Result |
| --- | --- | --- |
| `web_search` | `query` | Up to six titles and HTTP(S) links from Bing RSS. An empty feed and an unavailable provider have distinct statuses. |
| `github_read` | `url` | Title, repository, status and canonical URL for an issue or PR in the project's selected repository. |
| `market_compare` | `query` | US digital PC game listings on Steam and GOG with price in USD, link and retrieval time. Exact title matches appear in `offers`, related listings in `candidates`. Both storefronts report their own status. |

To enable GitHub reads, set `HARNESS_GITHUB_REPOS_FILE` to an operator-owned JSON file mapping project IDs to `owner/repository`. Public repositories work anonymously. For authorized private repositories, supply a read-only token through `HARNESS_GITHUB_READ_TOKEN` to the Java service. The client sends it only to the GitHub API and declines redirects.

Run `HARNESS_PUBLIC_LIVE=1 mvn -f backend/pom.xml -Dtest=PublicSourcesTest test` to replay the live session checks. The default tests use deterministic provider replies.

For a shopping task, ask the agent to search for part of a title, such as **Stardew**, and then compare **Stardew Valley**. A partial title can return candidates from both sources even when there are no exact offers. Compare the same title, region, currency and edition. Bundles, platforms and entitlements can differ. If a storefront is unavailable, the agent can still show the other storefront's listings.

## Проектный навык и два MCP в поручении

В сессии поручения инструмент `file_read` возвращает содержимое файла и выбранных для вершины навыков. Для проверки запустите Graph Harness на этом компьютере с подключённой моделью `gpt-6-luna` через ChatGPT Plus. Понадобятся Python 3, Git, работающий Docker и закреплённый Python-образ файлового исполнителя. [WorkspaceTools.java](../backend/src/main/java/dev/graphharness/sandbox/WorkspaceTools.java)

Из корня репозитория выполните команду, указав каталог профиля запущенной службы с файлами `service.port` и `client-token`. В примере указан стандартный путь для macOS.

```sh
python3 integrations/public-sources/skill_mcp_acceptance.py --profile "$HOME/Library/Application Support/Graph Harness"
```

| Режим | Что проверяет | Лимит обращений к модели |
| --- | --- | --- |
| `--mode direct` (по умолчанию) | Исследователь получает поручение напрямую. | 4 |
| `--mode board` | Диспетчер вызывает `list_peers` и выбирает Исследователя. Сценарий публикует его поручение по связи `task` через API доски. Доска отклоняет попытку Диспетчера забрать адресную задачу. Исследователь принимает её в отдельной сессии того же запуска. | 6 на обе вершины |

В обоих режимах только Исследователь получает `file_read`, выбранный `release-check/SKILL.md` и два MCP-инструмента. Он читает `README.md`, берёт код выпуска из навыка и передаёт его двум локальным серверам одним сообщением. Проверка сверяет идентификаторы вызовов и обе возвращённые метки с текстом ответа. В режиме `board` сценарий отправляет этот ответ в действие завершения задачи и повторно читает доску, проверяя результат, исполнителя, сессию и запуск.

В Electron этому пути соответствует **Новое поручение → Дополнительно → Действие → Только опубликовать на доске**. Адресную задачу можно принять, открыть сессию Исследователя и записать ответ в поле **Результат**. Кнопка **Поручить и начать** использует автоматический процесс. На этапе подготовки патча исполнитель получает только файловые инструменты, а на этапе голосования участники дают текстовый ответ.

После прогона сценарий останавливает временные MCP-серверы и удаляет временный Git-репозиторий. Служба убирает тестовый проект из списка и сохраняет историю поручения в своей базе.

## Навык сравнения цен

В Electron откройте **Инструменты → Навыки и инструкции → Новый навык…**. Введите имя `compare-game-prices`, импортируйте [готовый SKILL.md](../integrations/skills/compare-game-prices/SKILL.md) и сохраните его в Git. В настройках вершины выберите навык, чтение файлов и поиск игр в Steam и GOG.

Дайте агенту поручение «Прочитай README.md, найди базовую игру по запросу Stardew и сравни цены в Steam и GOG». При чтении файла агент получит выбранный навык. В журнале будут видны поиски по неполному и уточнённому названиям. Ответ должен назвать регион, сопоставимое издание, цены, ссылки и время получения.
