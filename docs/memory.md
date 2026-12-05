# Долговременная память

Находка, решение или заметка об артефакте сохраняется с исходным сообщением. Агент предлагает заметку, владелец видит её текст и источник и подтверждает запись. Поиск читает только подтверждённые записи. Ссылка `sourceUrl` позволяет получить исходное сообщение через API того же ядра и повторно проверяет область доступа.

Для обычной сессии видны записи её проекта. У попытки сравнения есть сохранённый предел последовательности. Она читает общие записи до этого предела и собственные записи. Такие записи не появляются в общем проектном журнале событий. Поиск по идентификатору, задаче или смыслу вычисляет область из сохранённой сессии.

## Доступ к эмбеддингам

Для семантического поиска и подтверждения новых записей ядро обращается только к настроенному шлюзу эмбеддингов. Точный поиск и чтение сохранённых источников работают без него. Задайте окружение службы через её конфигурацию.

- `HARNESS_MEMORY_GATEWAY_URL` — loopback-адрес утверждённого шлюза или открытого туннеля в виде `http://127.0.0.1:порт`.
- `HARNESS_MEMORY_GATEWAY_TOKEN` — отдельный секрет шлюза. Токен API ядра для подключения не подходит.
- `HARNESS_MEMORY_EMBEDDING_MODEL` — стабильный ID версии выдаваемых векторов.

Клиент отправляет `POST /api/v1/embeddings` с `requestId`, `model`, `purpose` (`query` или `passage`), `text` и `maxInputTokens` (512). Ответ содержит тот же `requestId`, `model` и `embedding`. Векторы хранятся вместе с ID модели. Шлюз должен использовать новый ID при смене пространства векторов или размерности. Этот интерфейс проверен на управляемом шлюзе. Производственный endpoint и доступ согласуются с владельцем LLM-шлюза.

## API памяти

Все маршруты находятся под `/api/v1/kernel/projects/{projectId}/sessions/{sessionId}/memory`.

- `GET` принимает `id`, `taskId` или `query`, а также необязательный `limit`.
- `POST /proposals` принимает `commandId`, `messageId`, `kind`, `text` и необязательный `taskId`. Сообщение должно принадлежать указанной сессии. Для привязки задачи нужна доска GH-13, а задача должна относиться к тому же запуску.
- `GET /proposals` показывает ожидающие подтверждения. `GET /proposals/{id}` позволяет открыть точное предложение.
- `POST /proposals/{id}/confirm` принимает `{"confirmed":true}`. Повтор возвращает прежнюю запись.
- `GET /{id}/source` возвращает исходное сообщение в пределах разрешённой области.

Агенту можно выдать гранты `memory_search` и `memory_propose`. Подтверждение записи доступно через авторизованный API владельца.

## Воспроизводимая проверка

Управляемый шлюз из тестового скрипта выполняет inference многоязычной E5 локально через ONNX Runtime. Он проверяет SHA-256 весов и токенизатора, применяет префиксы `query:` и `passage:` и отключает телеметрию модели. В тесте ядро передаёт текст только через этот шлюз. [Исходная модель с лицензией MIT](https://huggingface.co/intfloat/multilingual-e5-small) · [Закреплённый ONNX-экспорт](https://huggingface.co/Xenova/multilingual-e5-small/tree/761b726dd34fb83930e26aab4e9ac3899aa1fa78)

```sh
python3 -m venv .venv-memory
.venv-memory/bin/python -m pip install numpy tokenizers onnxruntime
mkdir -p memory-model
curl --fail --location https://huggingface.co/Xenova/multilingual-e5-small/resolve/761b726dd34fb83930e26aab4e9ac3899aa1fa78/onnx/model_quantized.onnx -o memory-model/model.onnx
curl --fail --location https://huggingface.co/Xenova/multilingual-e5-small/resolve/761b726dd34fb83930e26aab4e9ac3899aa1fa78/tokenizer.json -o memory-model/tokenizer.json
mvn -f backend/pom.xml verify
HARNESS_MEMORY_PYTHON="$PWD/.venv-memory/bin/python" HARNESS_MEMORY_MODEL_DIR="$PWD/memory-model" \
  node backend/scripts/memory-smoke.mjs
```

Не включайте виртуальное окружение и скачанные артефакты модели в репозиторий. Smoke создаёт два временных Git-репозитория, подтверждает записанную находку, перезапускает Java и ищет её переформулированным русским запросом. После остановки управляемого шлюза скрипт повторяет точный поиск.
