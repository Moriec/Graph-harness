# Служба Graph Harness

Java-служба работает независимо от Electron. На ноутбуке клиент подключается к службе в своём профиле и запускает её при первом открытии. После выхода клиента служба работает, пока ноутбук бодрствует и подключён к сети. Для круглосуточной работы установите ту же службу на постоянно включённом Linux-хосте.

## Установка на Linux с systemd

Понадобятся JRE 25, systemd и Git для работы с репозиториями. Для сборки JAR понадобятся JDK 25 и Maven. На машине сборки выполните `mvn -f backend/pom.xml verify`, затем перенесите `backend/target/harness-backend.jar` и файлы из `backend/deploy` на Linux-хост.

После установки Java проверьте, что `/usr/bin/java -version` показывает версию 25. Установите файлы из каталога, где они находятся.

```sh
sudo useradd --system --user-group --home-dir /var/lib/graph-harness --shell /usr/sbin/nologin graph-harness
sudo install -D -m 0644 harness-backend.jar /opt/graph-harness/harness-backend.jar
sudo install -D -m 0644 graph-harness.service /etc/systemd/system/graph-harness.service
sudo install -D -m 0600 service.env.example /etc/graph-harness/service.env
sudoedit /etc/graph-harness/service.env
sudo systemctl daemon-reload
```

Заполните в `service.env` токен API и независимый ключ шифрования настроек LLM. Команды для генерации указаны в примере. Передавайте токен клиентам по доверенному каналу. Сохраните ключ вместе с резервной копией зашифрованного хранилища. На диске файл с секретами должен быть доступен только root.

Служба стартует одной командой и поднимается после перезагрузки хоста.

```sh
sudo systemctl enable --now graph-harness.service
```

`systemctl status graph-harness.service` показывает состояние процесса. `journalctl -u graph-harness.service -b -n 100 --no-pager` показывает диагностику запуска. Для прикладной проверки укажите токен в переменной текущей оболочки и проверьте ответ `{"status":"ok"}`.

```sh
curl --fail-with-body --silent --show-error \
  -H "Authorization: Bearer ${HARNESS_API_TOKEN:?}" \
  http://127.0.0.1:17341/api/v1/health
```

```sh
sudo systemctl stop graph-harness.service
sudo systemctl restart graph-harness.service
```

Служба слушает `127.0.0.1:17341`. Каталог `/var/lib/graph-harness` создаёт systemd. Один экземпляр удерживает блокировку каталога на всё время работы. Настройки подключений хранятся в `llm-vault.json`. SQLite-хранилище ядра использует файл `kernel.sqlite` в этом же каталоге. Репозитории и рабочие копии находятся на том же хосте. Дайте пользователю `graph-harness` необходимые права на серверные репозитории и рабочие каталоги.

Для прямого запуска без systemd задайте обязательный токен API, приватный абсолютный `HARNESS_DATA_DIR` и `SERVER_PORT=17341`, затем выполните `java --enable-native-access=ALL-UNNAMED -jar harness-backend.jar`. Для сохранения настроек моделей задайте `HARNESS_LLM_STORAGE_KEY` и `HARNESS_LLM_STORAGE_FILE` в окружении службы. Для остановки отправьте процессу SIGTERM.

Подключения к провайдерам в существующем API сохраняются в зашифрованном хранилище службы. Настройка адреса и ключа отдельного LLM-шлюза зависит от версии клиента этого шлюза. Для проверки внешней модели используется согласованный тестовый ключ и пробный вызов после остановки Electron. Проверка Telegram зависит от установки адаптера GH-23.

## Ноутбук

Локальный Electron сохраняет ключ существующего хранилища настроек в системном хранилище учётных данных. Java-служба получает его при старте. Каталог службы совпадает с каталогом профиля Electron. Ошибки локального запуска отображаются в файле `service.log` этого каталога. Закрытие Electron оставляет процесс Java работающим. Для явной остановки завершите процесс Graph Harness Java средствами ОС, выбрав командную строку с `harness-backend.jar`. Повторный запуск Electron подключится к работающей службе или поднимет её заново.
