# Развёртывание через Docker

## Локальный запуск

Скопируйте `.env.example` в `.env` и задайте разные пароли `DB_PASSWORD` и `POSTGRES_ADMIN_PASSWORD`. Локальный Compose использует отдельные именованные тома для своего проекта. Пароли существующего кластера меняются средствами PostgreSQL.

```sh
docker compose config --quiet
docker compose up -d --build --wait
docker compose exec -T app curl --fail --silent http://127.0.0.1:8080/actuator/health
docker compose down
```

`docker compose down` сохраняет именованные тома. Бот может запускаться с `TELEGRAM_ENABLED=false` и пустым токеном. Для подключения Telegram пользуйтесь [инструкцией по настройке](TELEGRAM_SETUP.md).

## Установка на сервере

Публичный шаблон `compose.production.yml` принимает заранее собранные образы. Подставьте собственные теги и имена двух внешних томов в закрытой конфигурации.

```sh
docker build -t telegram-antibot-app:release .
docker build -t telegram-antibot-postgres:release docker/postgres
docker volume create antibot-data
docker volume create antibot-mtproto
```

Задайте `ANTIBOT_APP_IMAGE=telegram-antibot-app:release`, `ANTIBOT_DB_IMAGE=telegram-antibot-postgres:release`, `ANTIBOT_POSTGRES_VOLUME=antibot-data` и `ANTIBOT_MTPROTO_VOLUME=antibot-mtproto` вместе с паролями и остальным окружением. Используйте один проект и одну реплику бота на токен.

```sh
docker compose --env-file .env -f compose.production.yml -p telegram-antibot-production-selfhosted config --quiet
docker compose --env-file .env -f compose.production.yml -p telegram-antibot-production-selfhosted up -d --wait
```

Сначала проверьте запуск без токена и подготовьте резервное копирование. Перед обновлением создайте и проверьте копию, затем проверьте новый образ в изолированной среде. Применяйте Flyway на существующей БД через приложение. [Резервное копирование и восстановление](BACKUP_RECOVERY.md)
