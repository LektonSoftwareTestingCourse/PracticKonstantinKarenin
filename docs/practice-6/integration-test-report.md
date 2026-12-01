# Практика 6. Интеграционные тесты СМП

## 1. Граница уровней

Unit-тесты Authorization проверяют реакцию сервиса на статус карты, ошибки зависимостей и превышение лимита. В практике 4 результат `upsertLimitUsage` задавался через Mockito. `LimitUsageRepositoryIT` выполняет нативный `INSERT … ON CONFLICT` в PostgreSQL и проверяет число изменённых строк и состояние БД после коммита. На этом же уровне проверяются миграции Card Management, доставка через RabbitMQ, создание резерва и запись транзакции у Logger.

### Сравнение с H2

Проверки Card Management выполнены в отдельной временной копии на H2 2.3.232 в режиме `PostgreSQL`.

| Конфигурация | Результат |
| --- | --- |
| Flyway включён, `ddl-auto=validate` | Миграции V5.1–V5.7 применились. На V5.8 H2 отклонил `CREATE UNIQUE INDEX … WHERE status != 'DELETED'` с SQLSTATE `42000`. Контекст остановился до выполнения теста. |
| Flyway выключен, `ddl-auto=create-drop` | Round-trip и запрет дубликата активной карты прошли. Переиспользование PAN удалённой карты завершилось `PanCollisionException`. |

Hibernate создал из `CardEntity` обычное ограничение уникальности PAN, которое охватывает и удалённые карты. Проверки round-trip и активного дубликата на такой схеме подтверждают маппинг и базовую уникальность. Для проверки правила переиспользования PAN нужна фактическая схема PostgreSQL из Flyway.

## 2. Persistence-checklist

| Проверка | Где покрыта |
| --- | --- |
| Round-trip | `CardRepositoryIT` после коммита заново читает карту и сверяет все поля доменной модели. |
| Ограничения целостности | В `CardRepositoryIT` дубликат активной карты даёт `PanCollisionException` и оставляет одну строку. PAN удалённой карты переиспользуется, а в таблице остаются строки `ACTIVE` и `DELETED`. |
| Миграции на чистой БД | `CardRepositoryIT` запускает Flyway V5.1–V5.8 на пустом PostgreSQL. Hibernate валидирует готовую схему. В Authorization `limit_usage` создаёт Hibernate с `ddl-auto=update`, а Flyway создаёт `rrn_seq`. Сценарии Authorization проверяют совместимость сущности и SQL со схемой PostgreSQL. |
| Диалектный запрос | `LimitUsageRepositoryIT` проверяет первую вставку, накопление дневной и месячной суммы в прежней строке до дневного лимита и отсутствие изменений при превышении лимита на 0,01. |
| Транзакционность | Подготовка, операция и чтение в репозиторных тестах выполняются в отдельных транзакциях через `TransactionTemplate`. В сквозном сценарии JDBC-запросы читают изменения после завершения HTTP-вызова. |
| Асинхронная доставка | `TransactionLogDlqIT` сверяет тело и ID битого сообщения в DLQ, `x-death` с причиной `rejected`, число доставок и пустую основную очередь. Следующее валидное сообщение должно сохраниться в PostgreSQL. |

## 3. Изоляция

- Каждый тестовый класс объявляет свои статические `@Container`. Сквозной тест запускает JAR-файлы текущей сборки в изолированной сети Testcontainers. Один PostgreSQL-инстанс содержит три отдельные базы для Card Management, Authorization и Transaction Logger.
- Перед каждым тестом затрагиваемые таблицы очищаются через `TRUNCATE … RESTART IDENTITY CASCADE`. Справочник BIN и история Flyway сохраняются. Брокерные сценарии синхронно очищают основную очередь и DLQ. Сквозной тест также сбрасывает журнал запросов WireMock.
- Репозиторные тесты генерируют отдельный PAN для каждого сценария. В цепочке Card Management выдаёт PAN, тест формирует STAN, а Authorization выделяет RRN по контракту. Этот RRN связывает ответ Switch, резерв и запись Logger. Тест DLQ генерирует PAN, STAN и RRN для своей валидной транзакции.
- Асинхронные проверки используют Awaitility с интервалом 100 мс и предельным ожиданием 5 секунд. Из-за TTL DLQ в 60 секунд чтение начинается сразу после публикации. Топология DLX и DLQ повторяет конфигурацию Switch в тесте отдельного Logger.
- Для валидного сообщения в тесте DLQ используется формат Java-сериализации Switch и список разрешённых типов DTO. Битое сообщение маркируется `application/json` и проверяет отказ при преобразовании входного сообщения в `TransactionRequest`.

## 4. Сквозной сценарий

```mermaid
flowchart LR
    T[Интеграционный тест] -->|POST /api/cards| C[Card Management]
    T -->|POST /api/internal/route| S[Switch]
    S -->|POST /api/internal/authorize| A[Authorization]
    A -->|Чтение карты и резерв| C
    A -->|GET /api/bin/400000| B["BIN Lookup · unmanaged, WireMock"]
    S -->|POST /api/simulator/merchant/fee| M["Merchant Acquirer · unmanaged, WireMock"]
    S -->|smp.transactions / transaction.log| R["RabbitMQ · managed"]
    R -->|transaction-log| L[Transaction Logger]
    R -->|Отдельная очередь наблюдения| T
    A -->|limit_usage| P["PostgreSQL · managed"]
    C -->|cards, reservations| P
    L -->|transactions| P
```

В условии указан `/api/internal/authorize` как вход Switch. В текущем коде этот путь принадлежит Authorization. Тест вызывает фактический вход Switch `/api/internal/route` и проверяет `APPROVED`, доставку в RabbitMQ, суммы дневного и месячного использования, статус и сумму резерва, а также запись Logger с теми же RRN, STAN, PAN и комиссией из WireMock.

## 5. Запуск и самопроверка

Команда запуска из корня проекта с JDK 21, Maven и работающим Docker Engine.

```bash
mvn -B -ntp -f services/pom.xml -Pintegration-tests verify
```

Профиль использует Testcontainers 1.21.4 для совместимости с Docker Engine 29. [Примечания к выпуску Testcontainers](https://github.com/testcontainers/testcontainers-java/releases/tag/1.21.4)

| Пункт самопроверки | Статус |
| --- | --- |
| Четыре класса `*IT` в Maven Failsafe | Профиль `integration-tests` включает восемь тестовых методов. |
| PostgreSQL и RabbitMQ | Описаны статические контейнеры. У сквозного сценария отдельная сеть для четырёх сервисов и WireMock. |
| Изоляция и ожидания | Очистка выполняется в `@BeforeEach`. Бизнес-ключи создаются для каждого сценария. Асинхронные результаты проверяются Awaitility. |
| Poison message → DLQ | Проверяются первая доставка, состояние очередей и обработка следующего сообщения. |
| Два последовательных прогона на одном runner | Workflow `integration-tests` включает два `verify` и сохраняет отчёты каждого запуска отдельно. |
| Полный локальный прогон | `verify` и затем `clean verify` завершились `BUILD SUCCESS` на одной машине с Docker Engine 29.5.3. Каждый прогон выполнил 8 интеграционных и 150 unit-тестов без ошибок, падений и пропусков. |
| Удалённый CI | Ожидает публикации ветки автором. |
