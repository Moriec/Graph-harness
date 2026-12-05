# Исполнитель команд

Ядро вызывает `ContainerRunner.execute` после допуска команды по правилам проекта. Конструктор принимает каталог, в котором служба создаёт отдельную рабочую копию на каждый запуск. Родительский каталог принадлежит службе. Передавайте исполнителю каталог конкретного запуска, выбранный ядром по его ID. Внутри копии разрешена запись. Служба должна исключить из неё секреты и сокеты хоста.

Исполнитель использует локальный Docker с Linux-контейнерами. Образы закреплены по digest. Установите их командами из шага `Load shell images` в [.github/workflows/sandbox.yml](../.github/workflows/sandbox.yml). Вызов запускает `/bin/sh` из Alpine либо `pwsh` из Ubuntu. Для Docker Desktop под Windows нужен режим Linux containers. На macOS Docker Desktop исполняет команды в Linux VM.

Команда получает каталог `/work`, временную файловую систему в `/tmp` и среду контейнера. Сеть выключена, корневая файловая система доступна для чтения. Ограничены память, процессор, число процессов и время. В отчёт попадают код завершения, признак тайм-аута и первые 64 КиБ объединённого вывода. При потере связи с Docker до подтверждения удаления вызывающая сторона получает ошибку и должна проверить исход перед повтором.

На macOS и Linux при работающем Docker выполните:

```sh
HARNESS_DOCKER_TEST=1 HARNESS_PWSH_TEST=1 mvn -f backend/pom.xml -Dtest=ContainerRunnerTest test
```

Прогон на macOS подтвердил запуск обеих оболочек, запись в рабочую копию, недоступность файла хоста, код 19, ограничение вывода и отмену команды. Вызов из установленного приложения через правила GH-30 остаётся в приёмке.

## PowerShell на Windows

На Windows 10 или Windows 11 с локальным Docker Desktop в режиме Linux containers, PowerShell 7+, Java 25 и Maven запустите из корня репозитория:

```powershell
pwsh -NoLogo -NoProfile -File ./scripts/acceptance/windows-container.ps1
```

Сценарий проверяет, что Maven запускает Java на Windows, а Docker Desktop доступен через локальный named pipe. При необходимости он загружает закреплённый PowerShell-образ. Тест вызывает штатный `ContainerRunner`, сверяет версию `pwsh`, чтение и запись через `/work`, недоступность файла за пределами рабочей копии и остановку контейнера по тайм-ауту. Тест использует штатные параметры изоляции и bind mount исполнителя. В успешном прогоне появляется строка с именем хоста Java, версией PowerShell и результатами этих проверок.

[Диагностика стандартного Windows runner](https://github.com/Moriec/Graph-harness/actions/runs/47570760711) проверила образ `windows-2025-vs2026` версии `20261129.326.1`. На Windows Server 2025 Datacenter запустился PowerShell 7.6.10. Локальный Docker 29.7.2 сообщил `OSType=windows`. WSL 3.0.5.0 настроен на версию 2, установленных дистрибутивов нет, `wsl --system --exec uname -s` завершился с кодом −1. Этот запуск проверил конфигурацию runner. Для приёмки Linux-контейнера нужен Windows-хост с поддерживаемой установкой Docker Desktop. [Системные требования Docker Desktop](https://docs.docker.com/desktop/setup/install/windows-install/#system-requirements)

Диагностику можно повторить вручную в workflow `Container executor` с параметром `windows_probe`. PowerShell-тест с bind mount и тайм-аутом прошёл на macOS с Docker Desktop и `pwsh` 7.4.6 внутри контейнера. Прогон с Windows-хоста ещё требуется.
