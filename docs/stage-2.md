# Stage 2 — результаты и порядок пилота

15 декабря 2026 года. Готово к согласованию пилота в одном чате. Production, том БД и Compose не изменялись. Новая запись в индексы, поиск по архиву и его передача в LLM выключены по умолчанию.

## Что получает бот

1. Сохранённое сообщение с текстом или подписью проходит [лексическую индексацию](../README.md#stage-21--лексическая-память). V3 добавляет chat_search_documents с ревизией и GIN. Команды пропускаются. Связь с родителем учитывается при поиске. С Stage 2.5 вложенная Telegram-цитата не записывается как отдельное сообщение даже при выключенном поиске. Она всё ещё доступна в текущем рабочем диалоге Stage 1. Так ответ не возвращает в архив ранее удалённую или пропущенную при /memory_off реплику. Это не очищает уже накопленные записи.
2. V4 добавляет chat_embeddings с очередью, версией модели и vector(384). V5 разделяет возраст задания и время следующей попытки. [Фоновый обработчик](semantic-memory.md) берёт короткую аренду, вычисляет векторы вне транзакции и проверяет ревизии до публикации. Выбран multilingual-e5-small INT8 для локального CPU, компактного вектора и поиска русских перефразировок без выгрузки архива внешнему embedding API. [Сравнение моделей и формат входа](research/stage-2-episodic-memory.md).
3. [Гибридный поиск](hybrid-retrieval.md) совмещает FTS и точный cosine через RRF, до 10 кандидатов на ветку. Область задаёт входящий Telegram update, по умолчанию текущий чат и топик с отдельным NULL. FORCE RLS, проверки разрешений, границы времени и повторная проверка версий действуют независимо от LLM.
4. [Подготовка ответа](episodic-llm.md) распознаёт вопросы о прошлом локально. До трёх фрагментов в общем бюджете 2000 символов поступают как недоверенные данные в обычный запрос. При сбое одной ветки остаётся другая, при отсутствии доказательств модель получает инструкцию не выдумывать воспоминания. Указанная владельцем deepseek-4.1-flash проверялась только через локальную имитацию HTTP. Естественность ответов и соблюдение инструкций живой моделью пока не проверены.

## Проверки

Java 21, локальная одноразовая PostgreSQL 16.2 с pgvector 0.6.2. Команды из корня проекта после настройки [тестовой БД](../README.md#проверка). Использовать только пустую одноразовую БД, тесты меняют роли и очищают данные. На локальной Windows для тестовой JVM дополнительно указывался `-DargLine=-Duser.timezone=GMT`.

| Проверка | Итог |
|---|---|
| `./mvnw clean verify` | 619 прошли, пропусков и ошибок нет |
| `./mvnw -Psemantic clean verify` | Те же 619 прошли, пропусков и ошибок нет |
| `./mvnw -Psemantic -Dtest=HybridEvaluationIT,LocalE5IT -De5.dir=/models/e5 test` | Оба отдельных теста с реальной локальной E5 прошли |

Проверены изоляция чатов и топиков, RLS, разрешения, подмена инструкций, очистка производных данных, повторная доставка, истечение аренды и смена версии. При заблокированной fake-модели Bot.consume сохранил новый update и передал его в очередь обработчика за отведённые 2 секунды. Изменение родителя в этот момент отменило результаты уже взятой пары. Проверены отключение Stage 2 при действующей схеме, сохранение истории и отсутствие текста и идентификаторов в проверенных событиях поиска и вычисления векторов.

## Что находит поиск

[31 синтетическая реплика и 30 запросов](research/cases.txt). Первые 5 dev использовались для выбора порога. В таблице только 20 прежних test и 5 новых check, из них 20 с одним целевым сообщением и 5 без ответа. Успех означает попадание целевого сообщения на указанную позицию или выше. Для MRR промахи в первых восьми дают ноль.

| Поиск | Hit@1 | Hit@3 | MRR@8 | Непусто без ответа |
|---|---:|---:|---:|---:|
| FTS | 6/20 | 7/20 | 0,325 | 0/5 |
| Только cosine без порога | 15/20 | 19/20 | 0,852 | 5/5 |
| Гибрид с порогом 0,84 | 14/20 | 16/20 | 0,750 | 0/5 |

В 16/20 случаев гибрид собрал все ожидаемые реплики в одном фрагменте. На новых check прошли отпуск и перенос релиза, потеряна связь между Сочи и черноморским побережьем, оба вопроса без ответа дали пустую выдачу. Остальные пропуски касаются велосипеда, удалёнки и поездки без машины. Иногда рядом появляется посторонняя беседа из разрешённой области. Даже полный фрагмент с отменой созвона не гарантирует выбор последней договорённости.

HybridEvaluationIT печатает EVAL с позициями и полнотой, TIME с тремя временами в мс и GATE с выборкой, порогом, целью, позицией и размером выдачи до восстановления. Повторное ранжирование тех же кандидатов при 0,83 / 0,84 / 0,85 дало 17 / 16 / 13 попаданий в первые восемь и 1 / 0 / 0 ложных выдач на пяти вопросах без ответа. Оставили прежние 0,84. Порог касается только кандидатов без поддержки FTS. Маленький набор не доказывает превосходство гибрида или отсутствие ложных воспоминаний в реальном чате.

## Задержки и ресурсы

Один локальный прогон 30 запросов на CPU. Медианы FTS 17 мс, семантического поиска 31,5 мс, гибридного с JDBC и сборкой 63 мс. Вектор запроса около 2 мс, первая пачка из 8 с загрузкой 814 мс, следующие полные пачки 12 и 17 мс. [Ранние замеры RAM, EXPLAIN и подробный расчёт](research/stage-2-episodic-memory.md#бюджет-ресурсов) дают ориентир +392 MiB в Python, для JVM заложить 500–700 MiB сверх обычного процесса и проверить RSS. Веса и токенизатор около 135 MB. Нагрузка сервера, расход памяти JVM и планы SQL на большой истории не измерены.

| Сообщений | Дополнительные таблицы и индексы | Сценарий WAL | Ещё на перестроение и одну копию |
|---:|---:|---:|---:|
| 100 тыс. | 249 MB | 249–748 MB | 2 × 249 MB |
| 500 тыс. | 1247 MB | 1247–3741 MB | 2 × 1247 MB |
| 1 млн | 2494 MB | 2494–7482 MB | 2 × 2494 MB |

Расчёт на строку включает 1544 байта вектора, ориентировочно 600 байт остального heap с метаданными очереди, 200 GIN и 150 B-tree. Отдельного ANN нет. Заложить запас на раздувание таблиц и vacuum. Приоритет новых сообщений, каждый четвёртый цикл предпочитает историю. Один обработчик, пауза 2 с между циклами, типичная пачка до 8 на чат. При условных 2 документах/с 100 тыс. займут около 14 часов. После заполнения обрабатываются изменения. На одном ядре конкуренция за CPU и память может замедлять polling. Это короткая проверка работоспособности, прогноз производительности требует пилота.

## Мониторинг по журналу

Использовать существующие события SLF4J. Считать по интервалам, без текста, ID и содержимого LLM-запроса.

- `memory_queue` при первом проходе и каждые 30 циклов по одной строке на разрешённый активный чат. Для одного обхода суммировать pending, processing, failed, current, stale и history_remaining, брать максимум oldest_seconds. Это снимки. Stale означает несовместимую версию, правки убирают старый вектор сразу. Возраст охватывает очередь и выполняемые задачи, сохраняется при повторе. Для заданий до V5 отсчёт начинается с миграции. При остановленном worker снимков нет.
- `memory_backfill` показывает scanned, scheduled и finished по страницам. Завершение обхода не означает пустую очередь. Для продолжения сохранить cursor из CLI.
- `embedding_batch_done` суммировать indexed. В `embedding_batch_error` size считает неудачные попытки документов, включая повторы. Окончательные отказы видны в failed. Проверять также embedding_worker_error. Длительность пачки после взятия задания в duration_ms.
- `memory_embedding` считать вызовы и success=false по operation, длительность включает ожидание вычисления. `memory_search` считать обращения, status=UNAVAILABLE, hits, fragments и duration_ms. Доля fallback равна доле degraded=true, включая полную недоступность. Для доли пустых ответов считать fragments=0 среди успешных поисков, исключая DISABLED и UNAVAILABLE.
- `memory_prompt` показывает размер добавки вместе с инструкцией в context_chars. Доля decision=used среди решений показывает частоту передачи цитат при включённой функции. tool_calls всегда 0. Это не подтверждает использование цитаты в ответе.

## Последовательность пилота и откат

1. Получить разрешение на production. Проверить текущие RAM, лимиты, CPU, диск и восстановление резервной копии на отдельной БД. [Применить миграции](semantic-memory.md) до нового приложения. Для FTS достаточно V3. Для семантики нужен совместимый с установленной основной версией PostgreSQL pgvector, расширение и V4–V5. Существующий том сохранить.
2. Установить сборку с выключенными флагами, проверить запись, edit, reply, /memory_status и границы чата Stage 1. Для семантики подготовить локальные файлы модели и профиль semantic.
3. Под префиксом `memory.episodic` указать один разрешённый чат в allowed-chats, CURRENT_THREAD и indexing-enabled=true. Для векторов также semantic.indexing-enabled=true. Оставить enabled, semantic.enabled и llm-enabled выключенными. Проверить capture и очередь на новых репликах.
4. Выполнить одну страницу [BackfillMain](semantic-memory.md#управляемое-заполнение-истории) с after=0 и pages=1. Проверить RAM, WAL, очередь и polling до следующей страницы. Без команды старые сообщения не загружаются массово.
5. Проверить вопросы с известным ответом, отмену, соседний топик и отсутствие ответа на тестовом стенде через MemorySearchService. Включить enabled и при наличии модели semantic.enabled. В рабочем боте без llm-enabled автоматического поиска при ответе нет. Лишь после согласования передачи цитат провайдеру включить llm-enabled для пилота. Настройки требуют перезапуска.
6. Сравнить с исходными задержками, RSS, ошибками, размером очереди и качеством. При росте задержек остановить новые страницы, при необходимости отключить индексацию. При утечке между чатами немедленно отключить выдачу и проверить область доступа. Расширять список только после проверки результатов.

**Откат.** Выключить llm-enabled для прекращения добавления цитат. Для FTS без модели выключить semantic.enabled и semantic.indexing-enabled. Для остановки всей индексации выключить оба indexing-enabled. Для полного отката дополнительно выключить enabled внутри episodic и перезапустить. Сохранить историю, таблицы, триггеры и расширение. При возврате предыдущего JAR оставить актуальный мигратор с теми же путями Flyway. Схема расширяет V1–V2, триггер инвалидирует документы при правках старым SQL. Проверен режим отключения, запуск старого бинарника на боевой БД не проверялся. Старый код может снова сохранять вложенные цитаты.

**Удаление и смена модели.** /memory_off останавливает запись и эпизодический поиск, ранее сохранённая история остаётся доступной Stage 1. С разрешения владельца следовать [процедуре удаления истории](../README.md), проверить отсутствие строк чата в chat_messages, chat_search_documents и chat_embeddings после каскада. Учитывать backup, срок хранения у LLM-провайдера и отсутствие гарантированного уведомления об удалении в Telegram. Для смены модели остановить старые обработчики, сменить версию и контрольные суммы, повторить оценку и [постраничный обход](semantic-memory.md) с нуля. Другая размерность требует новой миграции.

**Stage 3.** Сначала оценить на согласованных примерах правильность авторства, отмен и отказов от ответа. Отдельно проверить перефразировки, пропущенные порогом. Для долговременных фактов хранить ссылку на источник, срок актуальности и отмену при изменении или удалении исходника.

<details>
<summary>Файлы Stage 2 относительно исходного проекта</summary>

- `README.md`
- `pom.xml`
- `src/main/java/ru/balladali/mashabot/core/handlers/message/GptConversationHandler.java`
- `src/main/java/ru/balladali/mashabot/memory/ChatContextBuilder.java`
- `src/main/java/ru/balladali/mashabot/memory/ChatMemoryService.java`
- `src/main/java/ru/balladali/mashabot/memory/MemoryMigrationMain.java`
- `src/main/java/ru/balladali/mashabot/memory/MemoryProperties.java`
- `src/test/java/ru/balladali/mashabot/memory/ChatMemoryIntegrationTest.java`
- `docs/episodic-llm.md`
- `docs/hybrid-retrieval.md`
- `docs/research/cases.txt`
- `docs/research/smoke.py`
- `docs/research/stage-2-episodic-memory.md`
- `docs/semantic-memory.md`
- `src/main/java/ru/balladali/mashabot/memory/EmbeddingIndex.java`
- `src/main/java/ru/balladali/mashabot/memory/EmbeddingProvider.java`
- `src/main/java/ru/balladali/mashabot/memory/EmbeddingRuntime.java`
- `src/main/java/ru/balladali/mashabot/memory/EmbeddingWorker.java`
- `src/main/java/ru/balladali/mashabot/memory/EpisodicPrompt.java`
- `src/main/java/ru/balladali/mashabot/memory/HybridMemorySearch.java`
- `src/main/java/ru/balladali/mashabot/memory/HybridRanking.java`
- `src/main/java/ru/balladali/mashabot/memory/LexicalDocument.java`
- `src/main/java/ru/balladali/mashabot/memory/LexicalMemorySearch.java`
- `src/main/java/ru/balladali/mashabot/memory/MemoryEvidenceBuilder.java`
- `src/main/java/ru/balladali/mashabot/memory/MemorySearchService.java`
- `src/main/java/ru/balladali/mashabot/memory/RecallIntent.java`
- `src/main/java/ru/balladali/mashabot/memory/ReplyChain.java`
- `src/main/java/ru/balladali/mashabot/memory/SemanticMemorySearch.java`
- `src/main/resources/db/migration/V3__lexical_memory.sql`
- `src/main/resources/db/semantic/V4__semantic_memory.sql`
- `src/main/resources/db/semantic/V5__embedding_queue_age.sql`
- `src/semantic/java/ru/balladali/mashabot/memory/BackfillMain.java`
- `src/semantic/java/ru/balladali/mashabot/memory/LocalE5.java`
- `src/test/java/ru/balladali/mashabot/memory/EmbeddingRuntimeTest.java`
- `src/test/java/ru/balladali/mashabot/memory/EpisodicPromptIntegrationTest.java`
- `src/test/java/ru/balladali/mashabot/memory/EpisodicPromptTest.java`
- `src/test/java/ru/balladali/mashabot/memory/HybridEvaluationIT.java`
- `src/test/java/ru/balladali/mashabot/memory/HybridRankingTest.java`
- `src/test/java/ru/balladali/mashabot/memory/LexicalDocumentTest.java`
- `src/test/java/ru/balladali/mashabot/memory/LocalE5IT.java`
- `src/test/java/ru/balladali/mashabot/memory/MemoryDatabaseFixture.java`
- `src/test/java/ru/balladali/mashabot/memory/SemanticIntegrationTest.java`
- `docs/stage-2.md`

</details>
