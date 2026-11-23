# Резервное копирование и восстановление

## Создание и проверка копий

Для установки на Linux используйте [планировщик](scripts/production/scheduled_backup.py) с Docker CLI, Python 3.11+ и закрытым каталогом архивов. Укажите тот же Compose project и те же имена внешних томов, что при [установке на сервере](DEPLOYMENT.md#установка-на-сервере). Для работы с архивом MTProto должна существовать авторизованная сессия.

```sh
export PROJECT=telegram-antibot-production-selfhosted
export POSTGRES_VOLUME=antibot-data
export MTPROTO_VOLUME=antibot-mtproto
export BACKUP_ROOT="$HOME/antibot-backups"
install -d -m 700 "$BACKUP_ROOT"

python3 -B scripts/production/scheduled_backup.py backup --root "$BACKUP_ROOT" \
  --project "$PROJECT" --postgres-volume "$POSTGRES_VOLUME" --mtproto-volume "$MTPROTO_VOLUME"
python3 -B scripts/production/scheduled_backup.py verify --root "$BACKUP_ROOT" \
  --project "$PROJECT" --postgres-volume "$POSTGRES_VOLUME" --mtproto-volume "$MTPROTO_VOLUME"
python3 -B scripts/production/scheduled_backup.py rehearse --root "$BACKUP_ROOT" \
  --project "$PROJECT" --postgres-volume "$POSTGRES_VOLUME" --mtproto-volume "$MTPROTO_VOLUME"
```

Для расписания запускайте `tick` с теми же аргументами каждые 10 минут через cron. Код планирует ежедневную копию в 03:10 и пробное восстановление в воскресенье в 05:40 по часовому поясу Europe/Minsk. Хранится до семи ежедневных и четырёх предыдущих еженедельных архивов. Последняя исправная и последняя восстановленная копии защищены от ротации.

PostgreSQL выгружается командой `pg_dump` с согласованным снимком. SQLite-сессия копируется через SQLite Backup API в режиме чтения. У каждого движка собственный снимок. Архив содержит контрольные суммы и не содержит `.env`. Храните конфигурацию отдельно. Для восстановления после потери диска нужна независимая закрытая копия. [PostgreSQL pg_dump](https://www.postgresql.org/docs/17/app-pgdump.html) · [SQLite Backup API](https://www.sqlite.org/backup.html)

## Пробное и рабочее восстановление

Команда `rehearse` восстанавливает PostgreSQL и SQLite в изолированной среде без Telegram. Она проверяет целостность SQLite, состав БД, Flyway и запуск приложения. Рабочие тома не используются.

Для рабочего переноса проверьте архив командой `state.py verify`. Определите целевые проект, тома и образ приложения. Остановите исходный и целевой worker, сохраните доступ к целевой БД и запустите `state.py restore` в окно обслуживания. Команда готовит отдельную БД и подменяет её только после проверок. Используйте `python3 scripts/production/state.py --help` для параметров. Дамп БД, сессию и конфигурацию храните с ограниченными правами.

## Панель владельца

«Резервные копии» в личном `/admin` показывает последнюю попытку, исправный архив, время подтверждённого восстановления и свободное место. `tick` публикует эти сведения для приложения. При включённых уведомлениях владелец получает сообщение при ошибке и после восстановления работы.
