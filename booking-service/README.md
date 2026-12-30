# booking-service

Сервис бронирования River Park. Отвечает за создание брони, проверку доступности, удержание и освобождение inventory, подтверждение, отмену, промокоды, напоминания и публикацию booking-событий.

## API

| Метод | URL | Описание |
| --- | --- | --- |
| `POST` | `/booking` | Создать бронь. Поддерживает `Idempotency-Key` |
| `GET` | `/booking` | Активные брони пользователя |
| `GET` | `/booking/inactive` | Отмененные, истекшие и failed-брони |
| `GET` | `/booking/{uuid}` | Бронь по UUID |
| `POST` | `/booking/search` | Поиск броней по фильтру |
| `POST` | `/booking/available/search` | Поиск доступных категорий номеров |
| `PATCH` | `/booking/{uuid}/cancel` | Отменить бронь |
| `PATCH` | `/booking/{uuid}/confirm` | Подтвердить бронь |

Swagger UI: `http://localhost:8084/swagger-ui.html`

## Бизнес-правила

| Правило | Значение по умолчанию |
| --- | --- |
| Максимум гостей | `6` |
| Минимум взрослых | `1` |
| Максимум взрослых | `4` |
| Максимум детей | `5` |
| Время HOLD | `15m` |
| Часовой пояс | `Asia/Novosibirsk` |

## Надежность

| Механизм | Где используется |
| --- | --- |
| `Idempotency-Key` | `POST /booking` |
| Sliding-window rate limit | Все booking endpoints, отдельно лимит на создание брони |
| Circuit breaker | HTTP-клиенты catalog/user |
| Timeout | HTTP-клиенты catalog/user |
| Transactional outbox | Booking Kafka events |
| Virtual threads | Внешние HTTP-задачи async booking chain |

## Кеширование бронирований

Кеш `booking-service:v2` в Redis обслуживает чтение брони по UUID и четыре списка пользователя. Произвольные фильтры и проверки доступности работают без этого кеша. Источник данных — PostgreSQL.

| Область | Ключ текущей версии | Суффикс ключа с данными вместо `version` |
| --- | --- | --- |
| Одна бронь | `booking-service:v2:bookingByUser:42:<id>:version` | `<uuid-версии>` |
| Список | `booking-service:v2:bookingPages:42:ACTIVE:version` | `<uuid-версии>:0:10` |
| Завершённые ранее | `booking-service:v2:bookingPages:42:EARLY_COMPLETED:version` | `<uuid-версии>:0:10:<дата-порога>` |

1. [VersionedRedisCache](src/main/java/ru/haritonenko/bookingservice/cache/service/VersionedRedisCache.java) читает UUID версии до запроса в БД. Если ключа нет, один из читателей создаёт его через `SET NX` с TTL. Читатель использует полученный UUID до конца операции.
2. При промахе данные из PostgreSQL записываются с этой же версией. Если параллельный запрос успел подтвердить бронь и сменить версию, запоздалая запись останется под старым ключом. Следующий читатель её не увидит.
3. После коммита [BookingCacheService](src/main/java/ru/haritonenko/bookingservice/cache/service/BookingCacheService.java) удаляет только указатели версий изменённой брони и списков, куда она входила до или после изменения. Ранее записанные данные удаляются по TTL. Откат сохраняет прежние версии.
4. При массовой очистке PostgreSQL возвращает удалённые строки через `DELETE … RETURNING`. Сервис объединяет повторяющиеся ключи списков и отправляет их в Redis порциями до 256 ключей. Пустая выборка не вызывает запросов в Redis.

Брони `CREATED` и страницы с ними не сохраняются. Для страниц с `HOLD` применяется самый короткий срок среди общего TTL, лимита кеширования удержания и оставшегося времени каждого удержания. Пустые страницы кешируются. Список `EARLY_COMPLETED` учитывает ту же дату порога, что и запрос в БД.

Метрика `booking.cache.requests` различает `hit`, `miss` и `bypass` по типу данных. При недоступности Redis чтение идёт в PostgreSQL. Метрика `booking.cache.invalidation.errors` учитывает ошибки сброса версий. Сбой после фиксации в PostgreSQL до сброса версии в Redis может оставить старые данные доступными до истечения TTL. При смене версии приложения экземпляры, работающие с прежним префиксом `v1`, следует вывести из обслуживания.

## Основные env

| Переменная | Пример | Назначение |
| --- | --- | --- |
| `BOOKING_DB_URL` | `jdbc:postgresql://localhost:5436/booking_db` | PostgreSQL URL |
| `BOOKING_DB_USERNAME` | `postgres` | Пользователь БД |
| `BOOKING_DB_PASSWORD` | `postgres` | Пароль БД |
| `BOOKING_SERVER_PORT` | `8084` | HTTP порт |
| `BOOKING_MAX_TOTAL_GUESTS` | `6` | Максимум гостей |
| `BOOKING_HOLD_TTL` | `15m` | Время удержания брони |
| `BOOKING_CACHE_TTL` | `5m` | Максимальный срок жизни данных и указателей версии в Redis |
| `BOOKING_CACHE_HOLD_TTL` | `30s` | Верхняя граница TTL для брони в HOLD и страниц с ней |
| `BOOKING_IDEMPOTENCY_TTL` | `24h` | TTL ключа идемпотентности |
| `BOOKING_RATE_LIMIT_MAX_REQUESTS_PER_WINDOW` | `120` | Общий лимит в минуту |
| `BOOKING_RATE_LIMIT_MAX_CREATE_BOOKING_REQUESTS_PER_WINDOW` | `20` | Лимит создания броней в минуту |
| `CATALOG_SERVICE_BASE_URL` | `http://localhost:8085` | URL catalog-service |
| `USER_SERVICE_BASE_URL` | `http://localhost:8083` | URL user-service |

## Пример `.env`

```env
BOOKING_DB_USERNAME=postgres
BOOKING_DB_PASSWORD=postgres
BOOKING_DB_NAME=booking_db
BOOKING_DB_PORT=5436
BOOKING_SERVER_PORT=8084
BOOKING_MAX_TOTAL_GUESTS=6
BOOKING_HOLD_TTL=15m
BOOKING_IDEMPOTENCY_TTL=24h
BOOKING_EXTERNAL_HTTP_VIRTUAL_THREADS_ENABLED=true
JWT_SECRET_KEY=<??? ?? ????, ??? ? user-service>
```

## Запуск

```powershell
.\mvnw.cmd -pl booking-service -am spring-boot:run
```

```powershell
cd booking-service
docker compose --env-file .env up --build -d
```
