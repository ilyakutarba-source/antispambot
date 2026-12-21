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

## Mini App для владельца

Подготовьте HTTPS-хост и направьте через reverse proxy только `/miniapp/` и подпути на HTTP-порт приложения `8080`. Прокси должен передавать POST-запросы к `/miniapp/api/` и заголовок `X-Telegram-Init-Data`. Оставьте заголовок вне журнала прокси, исключите кеширование API. Для прокси в отдельном контейнере подключите его к сети приложения и задайте `APP_BIND_ADDRESS=0.0.0.0`. PostgreSQL, порт приложения и Actuator остаются за прокси.

Передайте `MINI_APP_URL=https://panel.example/miniapp/` с фактическим HTTPS-хостом и `MINI_APP_CHAT_ID` с числовым ID группы из `TELEGRAM_CHAT_IDS`. Используйте существующие секреты и `OWNER_TELEGRAM_USER_ID`. При пустом URL `/admin` открывает обычную панель. При включённой Mini App команда `/admin` от владельца в личном чате отправляет кнопку «Открыть управление», а `/start` открывает панель с действиями. Проверяйте доступ с аккаунта владельца, с другого аккаунта и по прямой ссылке. Без свежих подписанных данных Telegram API не возвращает данные группы. [Валидация Telegram](https://core.telegram.org/bots/webapps#validating-data-received-via-the-mini-app)

Изменения настроек проходят через те же проверки, что и в панели Telegram. Кнопка «Далее» запрашивает одноразовое подтверждение на две минуты для конкретного значения и сеанса Telegram. Сервер погашает запрос до исполнения операции.

В D2 для статических ресурсов задан `Cache-Control: no-store`. При следующей смене CSS или JS обновите параметры версии обеих ссылок в `index.html`. После выпуска проверьте ответ 200 и заголовок кеширования для `/miniapp/`, CSS и JS через публичный прокси. Повторно откройте приложение из сообщения бота без принудительного обновления. [Приёмка D2](design-review/D2_ACCEPTANCE.md)
