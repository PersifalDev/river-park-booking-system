# River Park Booking System

Микросервисная система автоматизации бронирования номеров для отеля River Park в Новосибирске.

## Состав системы

| Модуль | Порт | Назначение |
| --- | ---: | --- |
| `user-service` | `8083` | Регистрация, авторизация, JWT |
| `booking-service` | `8084` | Оркестрация бронирования, inventory, HOLD, подтверждение, промокоды |
| `catalog-service` | `8085` | Категории номеров, услуги, правила проживания, фото |
| `telegram-bot` | `8086` | Пользовательский интерфейс |
| `payment-service` | `8087` | Учебная оплата без эквайринга, подтверждение оплаты на месте |
| `notification-service` | `8088` | Уведомления пользователя |
| `common-libs` | - | Общие DTO, Kafka events, security и page utilities |
| `infra` | - | Общий Docker Compose стенд |

## Основной сценарий

1. Пользователь выбирает даты, гостей и категорию номера.
2. `booking-service` проверяет ограничения гостей, доступность и цену.
3. `booking-service` удерживает inventory и переводит бронь в `HOLD`.
4. `payment-service` создает платежное намерение для оплаты на месте.
5. `notification-service` сохраняет уведомления.
6. Пользователь подтверждает бронь.
7. `payment-service` публикует подтверждение, `booking-service` переводит бронь в `CONFIRMED`.
8. После выезда inventory освобождается планировщиком.

`booking-service` является оркестратором саги. Бот не управляет состоянием бизнес-процесса, он только вызывает API и показывает результат пользователю.

## Технические решения

| Задача | Решение |
| --- | --- |
| Конкурентное бронирование | Inventory rows создаются заранее через `INSERT ... ON CONFLICT DO NOTHING`, затем перечитываются `SELECT ... FOR UPDATE` |
| Повторные запросы | `Idempotency-Key` на `POST /booking` |
| Защита API бронирования | Sliding-window rate limiter |
| Сетевые сбои | Timeout и circuit breaker для booking -> catalog/user |
| Kafka надежность | Transactional outbox в `booking-service` |
| Асинхронная цепочка брони | Virtual threads для внешних HTTP-задач |
| Документация API | Springdoc OpenAPI + Swagger UI |

## Требования

| Инструмент | Версия |
| --- | --- |
| Java | `25` |
| Maven | Wrapper из проекта |
| Docker | Docker Desktop / Docker Engine |
| Docker Compose | v2 |

## Запуск всей системы

```powershell
cd infra
docker compose --env-file .env up --build -d
```

Проверить конфигурацию из корня проекта можно без запуска контейнеров.

```powershell
docker compose --env-file infra\.env -f infra\docker-compose.yaml config --quiet
```

### Как передаются настройки

| Способ запуска | Переменные и адреса |
| --- | --- |
| Из IDE | Передай локальный `.env` в окружение процесса. По умолчанию приложение обращается к зависимостям через `localhost`. |
| Отдельный Compose | Использует `.env` модуля. К собственной БД и Kafka контейнер обращается по имени сервиса, к внешним приложениям через `host.docker.internal`. |
| Общий Compose | Использует `infra/.env`. Приложения обращаются друг к другу по именам сервисов и внутренним портам. |
| Исследовательский стенд | Использует `infra/.env.research.example` и оба Compose-файла из `infra`. Команды приведены в [инструкции стенда](test-scripts/research/README.md). |

Compose передаёт приложению только перечисленные в его `environment` переменные. Запись вида `BOOKING_HOLD_TTL:` берёт значение из окружения или выбранного файла `.env`. Если переменная не задана, Spring использует значение по умолчанию из `application.yaml`.

В Compose порт приложения в `.env` меняет публикацию на хосте. Например, при `BOOKING_SERVER_PORT=18084` браузер обращается к `localhost:18084`, а контейнеры общего стенда по-прежнему используют `booking-service:8084`. Для совместного запуска бронирования, оплаты и уведомлений используй общий стенд. В отдельных Compose каждый из этих модулей запускает собственную Kafka с портом хоста `9094` по умолчанию.

Для пяти HTTP-сервисов задай одинаковый `JWT_SECRET_KEY`. Если включаешь проверку внутренних запросов, используй одинаковый `INTERNAL_SERVICE_TOKEN` у вызывающих и принимающих сервисов. Для загрузки фото из отдельного контейнера бота задай каталогу доступный из контейнера адрес, например `CATALOG_PUBLIC_BASE_URL=http://host.docker.internal:8085`.

### Подключение к Redis

В общем стенде приложения подключаются к `shared-redis:6379`. Каталог использует логическую БД 1, Telegram-бот — БД 2, бронирование — БД 3, оплата — БД 4. Порт на хосте задаётся через `SHARED_REDIS_PORT` в `infra/.env` и по умолчанию равен `6381`.

При запуске из IDE приложения по умолчанию используют `localhost:6381`. Отдельный Compose каталога поднимает Redis сам. Отдельные Compose-файлы бронирования, оплаты и бота ожидают работающий Redis на `host.docker.internal:6381` в Docker Desktop. Чтобы изменить адрес, задай переменные соответствующего сервиса, например `BOOKING_SERVICE_REDIS_HOST` и `BOOKING_SERVICE_REDIS_PORT`.

## Локальная сборка

```powershell
.\mvnw.cmd -DskipTests compile
```

## Swagger UI

| Сервис | URL |
| --- | --- |
| User | `http://localhost:8083/swagger-ui.html` |
| Booking | `http://localhost:8084/swagger-ui.html` |
| Catalog | `http://localhost:8085/swagger-ui.html` |
| Telegram Bot | `http://localhost:8086/swagger-ui.html` |
| Payment | `http://localhost:8087/swagger-ui.html` |
| Notification | `http://localhost:8088/swagger-ui.html` |

## Общие переменные

| Переменная | Назначение |
| --- | --- |
| `JWT_SECRET_KEY` | Секрет подписи JWT |
| `JWT_LIFETIME` | Время жизни JWT в миллисекундах |
| `KAFKA_HOST_PORT` | Порт Kafka на хосте, по умолчанию `9094` |
| `KAFKA_BOOTSTRAP_SERVERS` | Адрес для запуска из IDE или с внешним брокером в отдельном Compose. Общий стенд использует `kafka:9092` |
| `SPRINGDOC_API_DOCS_ENABLED` | Включить `/v3/api-docs` |
| `SPRINGDOC_SWAGGER_UI_ENABLED` | Включить Swagger UI |
| `SPRINGDOC_SWAGGER_UI_PATH` | Путь Swagger UI |

Все `.env` добавлены в `.gitignore`, чтобы секреты не попадали в репозиторий.
