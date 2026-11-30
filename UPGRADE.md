# План доработки ntfy-android: токены и несколько адресов сервера

## 1. Результат анализа и границы работы

Обе доработки реализуемы в этой копии клиента. Для токена достаточно расширить модель учётных данных и общий построитель запросов, но полноценная поддержка также затрагивает UI, переподключение и backup. Для нескольких адресов требуется отдельная модель логического сервера и координатор последовательных попыток: простого `split(';')` в настройках недостаточно.

Предлагаемое поведение:

```text
Сервер «Домашний ntfy»
Постоянный ключ: https://push.example.org
Адреса: https://ntfy.home.arpa;https://push.example.org
Авторизация: Bearer + введённый токен

Новый цикл подключения:
  попытка https://ntfy.home.arpa
    успех -> читать сообщения по этому соединению
    отказ -> попытка https://push.example.org
      успех -> читать сообщения по этому соединению
      отказ -> общая пауза -> новый цикл с первого адреса
```

Под «одним соединением» далее понимается одна долгоживущая подписка JSON/WS на логический сервер, объединяющая его темы. Обычные запросы публикации, проверки доступа и скачивания могут кратковременно существовать одновременно с подпиской: они и сейчас используют отдельные HTTP-вызовы. Если запретить вообще любые одновременные HTTP-соединения, придётся приостанавливать подписку на время публикации и скачивания; для описанной задачи это не требуется.

Исходники приложения в рамках этой работы **не изменены**. Примеры ниже — проект изменений, а не готовый скомпилированный patch. Android SDK не устанавливался, Gradle и приложение не запускались. Выводы о текущем клиенте получены чтением кода; описание Bearer сверено с официальной документацией ntfy. Доступность конкретного домашнего сервера, его версия, reverse proxy и поддержка токенов не проверялись.

Локально создан Git baseline `e850165` (`Исходное состояние перед анализом доработок`). Исходный ZIP в каталоге `arch/` оставлен вне baseline, чтобы не дублировать архив в истории. Далее документ добавляется отдельным коммитом. Это локальная история без отправки во внешние репозитории.

Версии, **указанные в этом дереве**, а не утверждение об актуальных релизах: приложение `1.25.2`, `versionCode=63`, OkHttp `5.3.2`, Room `2.8.4`, `minSdk=26`, схема БД `18`: [app/build.gradle](<app/build.gradle#L11>), [Database.kt](<app/src/main/java/io/heckel/ntfy/db/Database.kt#L301>).

## 2. Как устроен существующий код

### 2.1. Аутентификация

| Место | Наблюдение | Значение для доработки |
| --- | --- | --- |
| [Database.kt](<app/src/main/java/io/heckel/ntfy/db/Database.kt#L259>) | `User(baseUrl, username, password)`; `baseUrl` — первичный ключ | Одна сохранённая учётная запись на сервер; отдельного типа авторизации нет |
| [Repository.kt](<app/src/main/java/io/heckel/ntfy/db/Repository.kt#L200>) | CRUD пользователей делегируется `UserDao` | Можно сохранить текущий интерфейс, расширив `User` |
| [HttpUtil.kt](<app/src/main/java/io/heckel/ntfy/util/HttpUtil.kt#L73>) | `requestBuilder` добавляет `Credentials.basic(username, password, UTF_8)`, затем custom headers | Главная точка добавления Bearer; одновременно здесь нужно исключить два `Authorization` |
| [ApiService.kt](<app/src/main/java/io/heckel/ntfy/msg/ApiService.kt#L88>) | `publish`, `poll`, `subscribe`, `checkAuth` используют общий builder | Изменение builder распространяется на основной HTTP API |
| [WsConnection.kt](<app/src/main/java/io/heckel/ntfy/service/WsConnection.kt#L79>) | WS handshake также строится через `HttpUtil.requestBuilder` | Для native Android WS можно передать Bearer заголовком; токен в URL не требуется |
| [UserFragment.kt](<app/src/main/java/io/heckel/ntfy/ui/UserFragment.kt#L162>) | Создание требует имя и пароль; пустой пароль при редактировании означает «оставить старый» | Нужен явный выбор Basic/Token и отдельная семантика замены токена |
| [AddFragment.kt](<app/src/main/java/io/heckel/ntfy/ui/AddFragment.kt#L324>) | Встроенный вход при добавлении подписки создаёт `User` из имени и пароля | Одного изменения настроек пользователей недостаточно |
| [SubscriberService.kt](<app/src/main/java/io/heckel/ntfy/service/SubscriberService.kt#L241>) | Пересоздание соединения зависит от хеша `username:password` | Смена токена должна менять конфигурацию соединения |
| [Backuper.kt](<app/src/main/java/io/heckel/ntfy/backup/Backuper.kt#L215>) | Есть отдельные backup DTO, ручное чтение/запись имени и пароля | Автоматически новое поле в backup не попадёт |

`checkAuth` проверяет право **чтения конкретной темы** через `/<topic>/auth`, а не валидность аккаунта вообще. Возвращает `false` на 401/403. Только для `user == null` допускает 404 старого сервера: [ApiService.kt](<app/src/main/java/io/heckel/ntfy/msg/ApiService.kt#L168>). Успешное чтение не гарантирует право публикации; эту разницу сохранить в UI.

### 2.2. Уже доступный обходной путь для токена

В этой копии существует редактор пользовательских HTTP-заголовков. При отсутствии сохранённого `User` для точного URL можно задать:

```http
Authorization: Bearer tk_ЗАМЕНИТЕ_НА_ТОКЕН
```

Это значение проходит через общий builder в HTTP API и WS. UI запрещает добавлять `Authorization`, если для сервера уже есть пользователь, и наоборот: [CustomHeaderFragment.kt](<app/src/main/java/io/heckel/ntfy/ui/CustomHeaderFragment.kt#L190>), [UserFragment.kt](<app/src/main/java/io/heckel/ntfy/ui/UserFragment.kt#L191>). Это вывод из кода, без проверки на устройстве.

Ограничения такого решения:

- Заголовок привязан к точной строке одного `baseUrl`; LAN и WAN сейчас будут разными серверами.
- `HttpUtil` использует `addHeader`, поэтому импортированные или неконсистентные данные могут создать несколько `Authorization`, несмотря на проверки UI.
- Значение обычного custom header не имеет специального режима маскировки токена во всех представлениях.
- Custom headers **вообще не представлены** в текущем `BackupFile`; после восстановления этот токен исчезнет: [Backuper.kt](<app/src/main/java/io/heckel/ntfy/backup/Backuper.kt#L406>).
- Встроенный экран входа всё ещё рассчитан на имя/пароль.

Официальный сервер также допускает токен в Basic при **пустом имени пользователя** и токене вместо пароля. Но текущий UI требует непустое имя, поэтому это не доступный обычному пользователю способ настройки в этой версии. Не предлагать фиктивное имя: оно меняет серверную интерпретацию. Предпочтительное штатное решение — явный режим Bearer.

### 2.3. Адрес сервера и соединения

| Место | Что делает сейчас | Почему важен постоянный ключ |
| --- | --- | --- |
| [DefaultServerFragment.kt](<app/src/main/java/io/heckel/ntfy/ui/DefaultServerFragment.kt#L117>) | Проверяет один `validBaseUrl`, удаляет завершающий `/` | Список должен разбираться до проверки URL |
| [Repository.kt](<app/src/main/java/io/heckel/ntfy/db/Repository.kt#L468>) | Хранит один default URL в SharedPreferences с fallback на старый ключ UnifiedPush | Нельзя записывать сюда `LAN;WAN`, пока потребители ожидают URL |
| [SettingsActivity.kt](<app/src/main/java/io/heckel/ntfy/ui/SettingsActivity.kt#L1149>) | При смене default сохраняет preference и обновляет summary | Уже существующие подписки не переносятся и не переподключаются |
| [Database.kt](<app/src/main/java/io/heckel/ntfy/db/Database.kt#L31>) | Уникальность подписки по `(baseUrl, topic)` | Замена ключа активным URL создаст дубли/разделит историю |
| [Util.kt](<app/src/main/java/io/heckel/ntfy/util/Util.kt#L57>) | `topicUrl*` просто конкатенируют строки | Строка с `;` не превращается в несколько запросов |
| [SubscriberService.kt](<app/src/main/java/io/heckel/ntfy/service/SubscriberService.kt#L230>) | Группирует instant-подписки по `baseUrl`, одна connection на группу | Группировать нужно по логическому серверу, а не по endpoint |
| [Connection.kt](<app/src/main/java/io/heckel/ntfy/service/Connection.kt#L36>) | `ConnectionId` включает URL, темы, протокол, хеши и force-version | Список и порядок адресов должны входить в версию конфигурации |
| [Repository.kt](<app/src/main/java/io/heckel/ntfy/db/Repository.kt#L598>) | Состояние/время отсутствия соединения хранятся в памяти по `baseUrl` | Отказ LAN при рабочем WAN не должен считаться двумя отдельными серверами |
| [NotificationParser.kt](<app/src/main/java/io/heckel/ntfy/msg/NotificationParser.kt#L74>) | Android notification ID вычисляется с участием `baseUrl` | При переключении нужен прежний логический ключ, иначе изменятся ID уведомлений |
| [CertUtil.kt](<app/src/main/java/io/heckel/ntfy/util/CertUtil.kt#L42>) | Pin и клиентский сертификат выбираются по точному URL | TLS должен настраиваться для фактического endpoint |

В обоих транспортных классах уже есть бесконечный retry одного URL. Если просто обернуть их создание циклом по адресам, первый объект останется повторять первый URL, а управление не перейдёт ко второму.

### 2.4. Особенности текущего retry и закрытия

По исходникам обнаружены следующие связанные проблемы; их нужно учесть при выделении одной попытки транспорта:

1. [JsonConnection.kt](<app/src/main/java/io/heckel/ntfy/service/JsonConnection.kt#L44>) повторяет один URL с задержками `5, 10, 15, 20, 30, 45, 60, 120` секунд. При чистом EOF повторяет сразу без паузы и не переводит Repository из `CONNECTED`.
2. JSON объявляет `CONNECTED` после успешного HTTP-ответа. HTTP 200 с HTML/пустым телом ещё не подтверждает поток ntfy.
3. JSON присваивает поле `call` **после** возврата блокирующего `ApiService.subscribe`. Закрытие во время `execute()` не может отменить ещё не опубликованный `Call`: [ApiService.kt](<app/src/main/java/io/heckel/ntfy/msg/ApiService.kt#L154>), [JsonConnection.kt](<app/src/main/java/io/heckel/ntfy/service/JsonConnection.kt#L89>).
4. WS сообщает `CONNECTED` в `onOpen`; `onFailure` назначает retry, но `onClosed` только меняет внутренний state: [WsConnection.kt](<app/src/main/java/io/heckel/ntfy/service/WsConnection.kt#L137>). Нормальное закрытие сервером также должно запускать failover.
5. WS retry зависит от exact alarm; в ветке без разрешения записывается только лог, запасного повтора нет: [WsConnection.kt](<app/src/main/java/io/heckel/ntfy/service/WsConnection.kt#L100>).
6. В WS `@Synchronized` методы используют монитор connection, а callback helper — монитор экземпляра `Listener`. Это разные блокировки. `close()` не инвалидирует `listenerId`, `onOpen/onMessage` не проверяют `closed`: [WsConnection.kt](<app/src/main/java/io/heckel/ntfy/service/WsConnection.kt#L203>).
7. Сервис сначала запускает новые connections, потом закрывает старые: [SubscriberService.kt](<app/src/main/java/io/heckel/ntfy/service/SubscriberService.kt#L277>). Для требования одного активного транспорта порядок нужно поменять.
8. Refresh при занятом `tryLock` просто теряется; stop не использует этот mutex, а refresh работает в `GlobalScope`: [SubscriberService.kt](<app/src/main/java/io/heckel/ntfy/service/SubscriberService.kt#L194>). Нужен управляемый service scope и очередь обновлений.

Это статические наблюдения о данной копии, а не результаты воспроизведения ошибок.

## 3. Штатная токенная аутентификация

### 3.1. Модель и миграция 18 → 19

Для небольшого изменения сохранить имя сущности `User` и существующие поля. Добавить тип авторизации и nullable token. Отсутствие строки `User` по-прежнему означает отсутствие штатных credentials; отдельная строка «anonymous» не нужна.

```kotlin
@Entity
data class User(
    @PrimaryKey @ColumnInfo(name = "baseUrl") val baseUrl: String,
    @ColumnInfo(name = "username") val username: String,
    @ColumnInfo(name = "password") val password: String,
    @ColumnInfo(name = "authType", defaultValue = "'basic'")
    val authType: String = "basic",
    @ColumnInfo(name = "token") val token: String? = null
) {
    // Строковое представление не должно содержать пароль или токен.
    override fun toString(): String =
        if (authType == "token") "Авторизация по токену" else username
}

val MIGRATION_18_19 = object : Migration(18, 19) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE User ADD COLUMN authType TEXT NOT NULL DEFAULT 'basic'")
        db.execSQL("ALTER TABLE User ADD COLUMN token TEXT")
    }
}
```

Зарегистрировать миграцию в builder, увеличить версию схемы до 19; позднее общий релиз с профилями будет использовать 20. Проверить соответствие SQL default и `@ColumnInfo`, получить новую экспортируемую схему на машине разработки. Сейчас схема 18 и цепочка миграций находятся в [Database.kt](<app/src/main/java/io/heckel/ntfy/db/Database.kt#L301>), старые схемы — в [каталоге схем](<app/schemas/io.heckel.ntfy.db.Database/18.json>).

Инварианты при сохранении и восстановлении:

- `basic`: непустое имя и пароль; `token = null`.
- `token`: непустой токен без префикса `Bearer `; `username = ""`, `password = ""`.
- Неизвестный `authType` — понятная ошибка конфигурации, а не анонимный запрос.
- Токен не обрезать и не изменять молча. Внешние пробелы можно удалить на этапе ввода с отображением результата, а внутренние пробелы, управляющие символы и CR/LF отклонять. Не фиксировать длину и обязательный `tk_` как неизменную часть протокола.
- При переключении типа очищать старый секрет в одной транзакции; при редактировании токена пустое поле означает «не менять» только для уже существующей записи типа token.

Поля имени/пароля для token оставлены пустыми ради совместимости структуры, а не для кодирования токена как пароля. `data class` остаётся носителем секретов: запретить логирование объекта целиком, его `copy()` и DTO с токеном.

### 3.2. Единая сборка Authorization

Пример замены логики общего builder. Здесь по-прежнему используются существующие `CustomHeader` и `USER_AGENT`; валидатор вызывается также при импорте, а не только в диалоге.

```kotlin
private fun authorizationValue(user: User): String = when (user.authType) {
    "basic" -> {
        require(user.username.isNotEmpty() && user.password.isNotEmpty()) {
            "Не заполнены имя пользователя или пароль"
        }
        Credentials.basic(user.username, user.password, UTF_8)
    }
    "token" -> {
        val token = requireNotNull(user.token) { "Не задан токен" }
        require(token.isNotEmpty() && token.all { it.code in 33..126 }) {
            "Токен содержит недопустимые символы"
        }
        "Bearer $token"
    }
    else -> error("Неизвестный тип авторизации")
}

fun requestBuilder(
    url: String,
    user: User? = null,
    customHeaders: List<CustomHeader> = emptyList()
): Request.Builder {
    val explicitAuth = customHeaders.filter {
        it.name.equals("Authorization", ignoreCase = true)
    }
    require(explicitAuth.size <= 1 && (user == null || explicitAuth.isEmpty())) {
        "Для сервера задано несколько способов авторизации"
    }
    val builder = Request.Builder().url(url).header("User-Agent", USER_AGENT)
    customHeaders.forEach { builder.addHeader(it.name, it.value) }
    if (user != null) {
        // header заменяет значение; для Authorization нужен ровно один заголовок.
        builder.header("Authorization", authorizationValue(user))
    }
    return builder
}
```

Политика конфликта намеренно явная: штатные credentials и custom `Authorization` несовместимы. Существующий custom Bearer можно предложить перенести в штатный token-режим, удалив заголовок в той же транзакции. Переносить автоматически только однозначное значение `Bearer <token>` после проверки, остальные схемы заголовка сохранять как custom. Не терять поддержку reverse proxy с собственным `Authorization`.

Basic и token передавать только в запросы к явно настроенным адресам. Не добавлять глобальный interceptor «для всех запросов»: вложения, иконки и HTTP actions могут вести на посторонние хосты. Для секретных заголовков запретить автоматические переходы на другой origin; безопаснее отключить redirects для API и показывать ошибку с предложением исправить URL. Переход на другой endpoint выполняет координатор по явному списку, а не HTTP redirect. Особое внимание mTLS: одного удаления HTTP Authorization недостаточно для защиты клиентского сертификата при redirect.

### 3.3. UI и обновление соединения

Изменить [UserFragment.kt](<app/src/main/java/io/heckel/ntfy/ui/UserFragment.kt#L25>) и [его layout](<app/src/main/res/layout/fragment_user_dialog.xml>): переключатель «Имя и пароль» / «Токен», скрываемое поле токена, маскировка, отсутствие имени в режиме token. При редактировании не заполнять секрет на экране, показывать «Оставьте пустым, чтобы не менять». При смене Basic → Token и обратно требовать ввод нового секрета.

Такой же выбор добавить во встроенный login [AddFragment.kt](<app/src/main/java/io/heckel/ntfy/ui/AddFragment.kt#L324>) и [его layout](<app/src/main/res/layout/fragment_add_dialog.xml>). В [SettingsActivity.kt](<app/src/main/java/io/heckel/ntfy/ui/SettingsActivity.kt#L953>) заменить отображение username для token-записей на нейтральную подпись. В [PublishFragment.kt](<app/src/main/java/io/heckel/ntfy/ui/PublishFragment.kt>) и [ShareActivity.kt](<app/src/main/java/io/heckel/ntfy/ui/ShareActivity.kt>) сообщения об отказе доступа не должны предполагать наличие имени.

`ApiService.checkAuth` продолжает проверять чтение темы, получая расширенный `User`. Исправить специальный anonymous-404: считать запрос анонимным только при отсутствии и `User`, и custom `Authorization`. Сейчас custom token проходит как `user == null`, что даёт излишне разрешительный fallback для 404.

В `ConnectionId` предпочтительна монотонная `configRevision`, увеличиваемая при изменении типа/токена/пароля/headers/endpoints/TLS, вместо хеша только имени и пароля. Если на первом этапе сохранять текущие хеши, включить `authType` и `token`; `hashCode()` не является шифрованием и допускает коллизии. Не выводить хеш секрета и секрет в логи. После сохранения/удаления credentials вызвать refresh сервиса; новый координатор закрывает старую попытку перед открытием новой.

Текущий `UserFragment.newInstance` помещает пароль в arguments. В новой форме передавать только ключ учётной записи, а прежний секрет получать через Repository при сохранении; токен не помещать в Bundle. Для секретных полей отключить сохранение введённого текста в view state и подсказки клавиатуры. При уничтожении формы незавершённый ввод придётся повторить — это осознанный компромисс.

Экспортный scrubber сейчас регистрирует только username/password: [SettingsActivity.kt](<app/src/main/java/io/heckel/ntfy/ui/SettingsActivity.kt#L629>). Добавить токены и секретные headers как дополнительную защиту, но прежде исключить их из исходных сообщений Log: очистка при экспорте не защищает Android log и внутреннюю БД логов. В частности, `UserActionWorker` логирует объект action с headers/body — заменить на безопасные метаданные действия. Не логировать целиком request, DTO credentials и пользовательские заголовки.

Ресурсы с новыми строками добавить в [основные strings](<app/src/main/res/values/strings.xml>) и [русские strings](<app/src/main/res/values-ru/strings.xml>); новые пояснения, ошибки, комментарии и логи писать по-русски. Другие переводы можно дополнить отдельно.

### 3.4. Хранение секретов и backup

Текущая БД хранит пароль обычным `TEXT`; ручной JSON backup содержит пароль открытым текстом: [Backuper.kt](<app/src/main/java/io/heckel/ntfy/backup/Backuper.kt#L370>). Добавление token `TEXT` сохраняет существующий уровень защиты, но не делает токен зашифрованным. Это нужно явно указать в интерфейсе экспорта. Шифрование секретов ключом Android Keystore — отдельная доработка с собственной обработкой потери ключа, переустановки и backup; не представлять его как уже имеющееся свойство.

У backup сейчас `FILE_VERSION=1`, а restore проверяет лишь magic: [Backuper.kt](<app/src/main/java/io/heckel/ntfy/backup/Backuper.kt#L47>), [Backuper.kt](<app/src/main/java/io/heckel/ntfy/backup/Backuper.kt#L399>). Предлагается версия 2 для токенов и профилей одновременно:

- Добавить nullable `authType`, `token` в backup DTO пользователя; при чтении v1 трактовать отсутствие типа как Basic. Gson может не вызывать Kotlin-конструктор с default, поэтому делать явную нормализацию nullable DTO.
- Проверять `version` до внесения любых изменений. Неизвестную будущую версию отклонять без частичного восстановления.
- Добавить `servers` с ключом профиля, упорядоченными endpoint и public URL; восстанавливать их до подписок и credentials. Одинарные v1 URL создавать как одноадресные профили.
- Добавить явную сериализацию custom headers. Заголовки могут содержать токены и другие секреты: при экспорте «без учётных данных» исключать все custom headers либо экспортировать только отдельно классифицированные несекретные.
- Сейчас `clientCertificates` экспортируются при `withSettings`, даже при `withUsers=false`; PKCS#12 и пароль являются секретами. В новом формате исключать их в режиме без секретов. Trusted certificates секретом не являются.
- В режиме без секретов исключать пользователей, token, секретные headers и клиентские сертификаты. `defaultBaseUrl`/ключ профиля и endpoint можно сохранять.
- Конфликты импортируемых профилей и секретов сначала валидировать целиком, затем применить транзакционно; при несовпадении существующих LAN/WAN credentials не выбирать один пароль автоматически.
- Обратная совместимость: новый клиент читает v1 и v2; восстановление v2 старым приложением не поддерживать. Старый restore игнорирует незнакомые поля и может импортировать неполную конфигурацию, поэтому предупреждать о требуемой версии клиента, не обещать безопасный downgrade.

## 4. Несколько URL одного логического сервера

### 4.1. Семантика и условия корректности

Список содержит **альтернативные маршруты к одному серверу**, а не независимые узлы с одинаковыми названиями тем. LAN URL и WAN URL должны вести к одному ntfy с одними пользователями, ACL, message ID, cache и файлами. Для независимых серверов понадобятся репликация, отдельные курсоры и разрешение конфликтов, чего этот план не предполагает.

Настройки пользователя:

```text
Название: Домашний ntfy
Адреса подключения: https://ntfy.home.arpa;https://push.example.org
Публичный адрес: https://push.example.org
Авторизация: Токен
```

Порядок — приоритет. При старте, ручном retry, изменении конфигурации и переходе default network начинать с первого адреса. После успешного подключения удерживать его до разрыва/указанного события. Периодически открывать вторую подписку для проверки LAN не нужно. После обрыва уже работавшего соединения начинать новый обход с первого адреса; если в нём попытка первого адреса уже завершилась неудачей, перейти ко второму без повтора первого в этом же обходе.

Возвращение домой обычно меняет default network и уже вызывает reconnect в [Application.kt](<app/src/main/java/io/heckel/ntfy/app/Application.kt#L34>). Если доступ к LAN появился без смены default network (например, изменился маршрут VPN), стабильный WAN останется выбранным до следующего reconnect. Для автоматического возврата в таком случае можно отдельно добавить последовательную перепроверку по событию маршрута/по ручной команде, с кратким разрывом. Нельзя одновременно обещать бесшовную проверку доступности LAN, отсутствие любых дополнительных соединений и немедленный возврат при любом изменении маршрута.

Наличие Wi-Fi не доказывает доступность домашнего сервера; отсутствие проверенного Интернета не доказывает отсутствие LAN. Существующая `isNetworkAvailable` проверяет наличие active network — сохранить работу в домашней сети без Интернета. Default network callback не обеспечивает выбор локальной Wi-Fi сети, если Android оставил мобильную сеть default. Явное подключение к не-default Wi-Fi через отдельный `Network`/socket factory — дополнительный этап, если такое поведение понадобится; один список URL сам по себе это не решает.

### 4.2. Минимальная модель без массового переноса подписок

Рекомендуемый компромисс для этой кодовой базы: оставить `Subscription.baseUrl` и `User.baseUrl` **постоянным каноническим ключом**, добавить отдельный профиль. Ключ при создании равен существующему URL и после создания не меняется при перестановке endpoint. Обычно удобно выбрать публичный URL. Он остаётся валидным URL для старых представлений, но сетевой слой обязан разрешать его через профиль.

```kotlin
@Entity
data class ServerProfile(
    @PrimaryKey val canonicalBaseUrl: String,
    val displayName: String?,
    val publicBaseUrl: String,
    @ColumnInfo(defaultValue = "0") val configRevision: Long = 0
)

@Entity(
    primaryKeys = ["canonicalBaseUrl", "position"],
    indices = [Index(value = ["url"], unique = true)]
)
data class ServerEndpoint(
    val canonicalBaseUrl: String,
    val position: Int,
    val url: String
)
```

Уникальность endpoint URL между профилями — предлагаемое ограничение MVP: один и тот же origin нельзя случайно назначить двум логическим серверам с разными credentials. Удаление профиля/замена списка выполняются транзакционно; добавить Room foreign key с удалением endpoint либо обеспечить эквивалентную проверку DAO. В будущей полной нормализации можно перейти на UUID `serverId`, но это существенно больше миграций подписок и внешних ссылок и для первого релиза не обязательно.

Политика конфигурации:

| Данные | Ключ |
| --- | --- |
| Подписки, курсор, состояние соединения, identity уведомлений | `canonicalBaseUrl` |
| Basic/Token | `canonicalBaseUrl`, общие для явно заданных endpoint профиля |
| Порядок адресов | `ServerEndpoint.position` |
| Trusted pin, клиентский сертификат | фактический `endpoint.url` |
| Custom headers | фактический `endpoint.url`, чтобы не переносить секрет reverse proxy на LAN автоматически |
| UnifiedPush / ссылки для внешних отправителей | отдельный `publicBaseUrl` |
| Текущий активный адрес | память приложения, не первичный ключ и не источник долговременной identity |

Настройка профиля означает согласие использовать его штатные credentials на **всех явно перечисленных адресах**; это пояснить рядом со списком. Endpoint-specific headers имеют собственную привязку; если они содержат Authorization при наличии штатных credentials профиля — отклонять конфликт для всего профиля. Один credential работает на разных адресах только если принимается соответствующими серверами/proxy; разные схемы proxy-auth и ntfy-auth требуют отдельного согласованного механизма.

### 4.3. Миграция 19 → 20 и старые данные

Добавить сущности, DAO и схему 20. При миграции собрать уникальные непустые `baseUrl` из `Subscription`, `User`, `CustomHeader`, `TrustedCertificate`, `ClientCertificate`; для каждого создать профиль с единственным endpoint, `publicBaseUrl = canonicalBaseUrl`, `configRevision=0`. Существующие подписки и notification ID не менять. Вставки — через подготовленные параметры/SQL `INSERT ... SELECT`, без склейки пользовательских строк в SQL.

Default URL и старый `SHARED_PREFS_UNIFIED_PUSH_BASE_URL` находятся в SharedPreferences и недоступны обычной SQL-миграции. После открытия БД в Repository/bootstrap идемпотентно создать одноадресный профиль для legacy default и встроенного app URL, если их ещё нет. Не применять destructive migration как способ обхода несовпадения схемы: в текущем builder она включена, поэтому особенно важно добавить полную цепочку 18 → 19 → 20 и проверить её на копии БД.

Редактирование списка профиля не меняет ключ и действует на все уже связанные подписки после refresh. Изменение сервера **по умолчанию** означает выбор профиля для новых операций, как сейчас; не переносить автоматически все подписки на другой сервер. В интерфейсе отделить «Выбрать сервер по умолчанию» от «Изменить адреса этого сервера».

Если пользователь уже завёл два отдельных набора LAN/WAN-подписок, не объединять их автоматически по совпавшим темам. Предложить отдельную операцию объединения: выбрать остающийся профиль, согласовать credentials/TLS/headers, сопоставить темы и subscription ID, перенести историю транзакционно, обработать коллизии, перепроверить UnifiedPush регистрации. В MVP допустимо оставить объединение ручным, объяснив необходимость сначала настроить альтернативные адреса у нужного профиля.

### 4.4. Разбор строки адресов

Строка `;` — формат ввода/отображения, в БД адреса хранятся отдельными строками. Не распространять строку списка по всем API. Следующий пример использует тот же запрет base-path, который уже принят существующим `validBaseUrl`, но дополнительно запрещает query, fragment и userinfo:

```kotlin
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun parseEndpointList(input: String): List<String> {
    val parts = input.split(';').map { it.trim() }
    require(parts.isNotEmpty() && parts.none { it.isEmpty() }) {
        "Укажите адреса без пустых элементов между точками с запятой"
    }
    val normalized = parts.map { part ->
        val url = requireNotNull(part.toHttpUrlOrNull()) {
            "Некорректный адрес сервера"
        }
        require(url.username.isEmpty() && url.password.isEmpty()) {
            "Не указывайте учётные данные внутри адреса"
        }
        require(url.query == null && url.fragment == null) {
            "Адрес сервера не должен содержать параметры или фрагмент"
        }
        require(url.encodedPath == "/") {
            "Путь после адреса сервера не поддерживается"
        }
        // HttpUrl приводит хост и стандартный порт к единому виду.
        url.toString().removeSuffix("/")
    }
    require(normalized.distinct().size == normalized.size) {
        "Один адрес сервера указан несколько раз"
    }
    return normalized
}
```

Пустое поле в диалоге default означает сброс к встроенному профилю — обрабатывается вызывающей стороной **до** `parseEndpointList`. Для редактирования профиля пустой список запрещён. Ошибку в UI полезно привязать к номеру элемента, не выводя исходную строку с возможным секретом. IPv6 в квадратных скобках и нестандартные порты разбирает `HttpUrl`; разделитель `;` для origin без path допустим как формат настроек. Не сортировать список автоматически.

HTTP можно сохранить для совместимости текущего клиента, но при включённом credential явно предупреждать, что LAN HTTP передаёт секрет без шифрования; HTTPS предпочтителен на обоих маршрутах. Не отключать проверку TLS, чтобы «быстрее заработало».

### 4.5. Разрешение профиля в сетевой запрос

Не перегружать один аргумент `baseUrl` двумя значениями. Внутренний контекст операции должен явно содержать логический ключ и endpoint:

```kotlin
data class ResolvedServerRequest(
    val canonicalBaseUrl: String,
    val endpointUrl: String,
    val user: User?,
    val customHeaders: List<CustomHeader>,
    val revision: Long
)

// Пример использования после выбора endpoint координатором/resolver.
suspend fun buildPollRequest(
    context: Context,
    server: ResolvedServerRequest,
    subscription: Subscription
): Pair<OkHttpClient, Request> {
    val url = topicUrlJsonPoll(
        server.endpointUrl, subscription.topic,
        subscription.lastNotificationId ?: ApiService.SINCE_ALL
    )
    val request = HttpUtil.requestBuilder(url, server.user, server.customHeaders).build()
    // TLS привязывается к адресу, на который фактически отправляется запрос.
    val client = HttpUtil.defaultClient(context, server.endpointUrl)
    return client to request
}
```

Ответ poll/stream разбирать с `baseUrl = canonicalBaseUrl`, а не с endpoint: иначе `deriveNotificationId` изменит Android notification ID после переключения. Запросы строятся с endpoint, а чтение User и состояние выполняются с canonical key. Для подписки, проверки доступа и публикации применять тот же принцип. Во всех примерах новые типы/функции следует подключить к существующим imports и DAO в ходе реализации; это не независимые вставляемые файлы.

## 5. Координатор последовательного подключения

### 5.1. Контракт транспорта

Ввести `FailoverConnection` поверх **одной попытки** JSON/WS. Текущие `JsonConnection` и `WsConnection` нужно разделить на transport и retry policy. Бесконечный retry и собственные таймеры из транспорта убрать, чтобы ими владел только координатор.

Пример контракта нового слоя:

```kotlin
interface EndpointAttempt {
    // Вызывается до открытия транспорта; объект уже доступен координатору для отмены.
    // Подтверждает поток ntfy, затем читает до EOF/ошибки/отмены.
    // Возвращает только после остановки; callbacks обязаны проверять generation.
    suspend fun run(onReady: () -> Unit, onEvent: suspend (String) -> Unit)

    // Должен быть идемпотентным. Отменяет также execute/handshake до ответа.
    suspend fun cancelAndJoin()
}
```

Это проект интерфейса; `run` и отмена потребуют адаптера для блокирующего `Call` и асинхронного WS. `Call` регистрировать в объекте попытки до `execute()` и связывать отмену coroutine с `call.cancel()`. Ответ/`BufferedSource` закрывать в `finally/use`. Для WS хранить socket сразу, при принудительной остановке отменять незавершённый handshake и транспорт, дождаться выхода адаптера; graceful `close()` сам по себе не является барьером завершения.

«Подключён» означает успешный HTTP/WS handshake **и валидный служебный пакет ntfy `open`** либо допустимое первое ntfy-событие совместимого сервера. Для JSON дополнительно проверить Content-Type и структуру JSON; HTML 200 не должен блокировать WAN. В [NotificationParser.kt](<app/src/main/java/io/heckel/ntfy/msg/NotificationParser.kt#L22>) служебные события сейчас отбрасываются: распознавать готовность отдельно до notification parser. Не ждать первого пользовательского сообщения, иначе пустая тема никогда не станет connected.

Параметры для первого прототипа: общий deadline установления одной попытки 10 секунд, включая DNS/TCP/TLS/HTTP и готовность протокола, далее обычное чтение JSON с существующим timeout 77 секунд или WS с существующей политикой ping. Это проектные значения для проверки, а не измеренное оптимальное время. Одного `connectTimeout` недостаточно: он не ограничивает всю подготовку и ожидание первого пакета. Таймер deadline после готовности снять; вечному stream нельзя назначать 10-секундный `callTimeout` на всю жизнь. Блокирующие операции должны иметь фактическую отмену: `withTimeout` без `Call.cancel()` не гарантирует освобождение.

### 5.2. Алгоритм

Следующий код — **псевдокод** центрального цикла; `factory`, `state`, `retryWait`, `stableSession` и `outcome` обозначают новые компоненты и требуют реализации, это не готовый Kotlin-класс:

```text
Пока сервис активен:
    дождаться наличия подходящей сети
    зафиксировать snapshot профиля и generation
    для endpoint в snapshot.endpoints в исходном порядке:
        если generation устарело: завершить обход
        создать объект одной попытки и зарегистрировать его как current
        состояние = CONNECTING (canonical key, endpoint, generation)
        запустить попытку с deadline готовности
        при ready:
            проверить generation
            activeEndpoint = endpoint
            состояние = CONNECTED
            читать/последовательно обрабатывать события до окончания
        при любом окончании:
            инвалидировать callbacks этой попытки
            cancelAndJoin, закрыть response/source/socket
            удалить current и activeEndpoint
        если остановка/смена сети/конфига: перейти к новому snapshot
        если соединение работало стабильно и оборвалось:
            начать новый обход с первого endpoint
        иначе:
            перейти к следующему endpoint без backoff
    если весь обход неуспешен:
        состояние = CONNECTING, список причин, время следующего обхода
        дождаться общего backoff или сигнала сети/конфига/retry
```

Для ранних обрывов ввести критерий стабильности, например 30 секунд работы; до него считать попытку неустойчивой и продолжать текущий обход. Иначе LAN, который принимает handshake и сразу рвёт поток, будет бесконечно вытеснять рабочий WAN. После полного неудачного обхода использовать существующую шкалу 5…120 секунд с небольшим jitter. Счётчик сбрасывать после устойчивой сессии, не после одного handshake. При новом цикле порядок всё равно начинается с первого адреса.

### 5.3. Отказы и политика перехода

| Событие | Действие |
| --- | --- |
| DNS, connection refused, timeout, EOF, WS close/failure | Остановить текущую попытку, продолжить последовательный алгоритм |
| 502/503/504 и другие временные 5xx при установлении | Следующий endpoint; после всех адресов backoff |
| 401/403 | Следующий явно настроенный endpoint в этом обходе, сохранить ошибку; при отказе всех показать ошибку credentials/ACL; без отката на anonymous/Basic |
| 429 | Уважать `Retry-After` на уровне логического сервера, не обходить квоту сменой URL |
| Неверный Content-Type/не ntfy/404 WS endpoint | Диагностика endpoint; следующий адрес; не включать незаметно другой протокол |
| Невалидный pin/hostname/TLS handshake | Не ослаблять TLS; записать причину адреса, попробовать следующий настроенный адрес с его собственной TLS-конфигурацией |
| Неизвестный authType, пустой token, конфликт Authorization, некорректный URL | Ошибка конфигурации до открытия сокета; ждать исправления, не вращать цикл запросов |
| Отмена, stop, устаревшее generation | Завершение без retry и без изменения состояния новой попытки |

Переход после 401/403 выбран сознательно: LAN proxy может отличаться от WAN proxy. Если LAN авторизован, WAN вообще не пробуется. При отказе обоих адресов UI должен показывать, где был 401 и где 403; 403 может означать отсутствие прав темы, а не неверный токен. В WS классифицировать 401/403 **до** общего `ProtocolException`: сейчас порядок обратный, поэтому ошибка авторизации может выглядеть как отсутствие поддержки WS.

### 5.4. Единственность, поколения и lifecycle

- Карта сервиса содержит один координатор на canonical key, не отдельные записи на каждый endpoint.
- На смене snapshot сначала инвалидировать поколение старого координатора, отменить его попытку/таймер и дождаться завершения; затем создать новый. В [SubscriberService.kt](<app/src/main/java/io/heckel/ntfy/service/SubscriberService.kt#L277>) поменять порядок «создать → закрыть» на «закрыть и дождаться → создать».
- `generation`/`attemptId` передавать со всеми событиями `ready`, `error`, `message`, `closed`. Просроченный callback не может изменить состояние, курсор и уведомления.
- Один actor/очередь команд координатора сериализует start/retry/network/config/stop. Для refresh сервиса использовать coalescing-очередь с обязательным повторным чтением последнего desired state вместо пропуска при `tryLock`.
- Заменить `GlobalScope` в lifecycle сервиса управляемым scope; stop закрывает scope и координаторы под тем же механизмом сериализации. Отложенный refresh после stop не должен создать соединение.
- При отсутствии сети закрыть transport, сохранить foreground service, как делает текущий код. Сигнал появления сети прерывает backoff и начинает обход с первого адреса.
- Состояние `ConnectionDetails` дополнить `activeEndpoint`, `attemptedEndpoint`, списком последних ошибок. `disconnectedSince` остаётся общим на сервер, не обнуляется на каждой неудачной попытке. Общий `CONNECTED` публиковать только после готовности потока.
- Повторы должны работать и без exact alarm. При переносе текущей alarm-политики в координатор добавить fallback и проверить Doze/ограничения фона на реальном устройстве; простой coroutine `delay` не доказывает своевременное пробуждение Android.

Клиент может гарантировать одну принадлежащую ему живую попытку/подписку. После физического разрыва сети сервер некоторое время может считать старый TCP-сокет открытым; мгновенное исчезновение такого серверного сокета клиент гарантировать не может.

## 6. Получение пропущенных сообщений и dedup

При переключении не создавать новые `Subscription` и не менять их `id`. Переносить `since` допустимо только между адресами того же backend. До следующей попытки дождаться подтверждённой обработки уже полученных событий; generation защищает от запоздалых callback, но само по себе не завершает запись БД.

Текущее состояние:

- JSON/WS используют один `since` на группу тем, полученный через `getLastNotificationId(subscriptionIds)`, либо `SINCE_NONE`: [JsonConnection.kt](<app/src/main/java/io/heckel/ntfy/service/JsonConnection.kt#L46>), [WsConnection.kt](<app/src/main/java/io/heckel/ntfy/service/WsConnection.kt#L79>).
- DAO выбирает курсор подписки с наиболее свежим timestamp неудалённой notification; это не обязательно последний подтверждённый элемент общего потока: [Database.kt](<app/src/main/java/io/heckel/ntfy/db/Database.kt#L567>).
- Входящие события сервис обрабатывает отдельными `GlobalScope.launch`, поэтому порядок записи может отличаться от порядка чтения: [SubscriberService.kt](<app/src/main/java/io/heckel/ntfy/service/SubscriberService.kt#L422>).
- `addNotification` делает отдельные lookup, изменение sequence, update cursor и insert, без общей транзакции: [Repository.kt](<app/src/main/java/io/heckel/ntfy/db/Repository.kt#L135>). Два обработчика могут оба вернуть `true`, хотя insert использует `IGNORE`.
- Ключ Notification составной `(id, subscriptionId)`, а `get(id)` ищет только `id`: [Database.kt](<app/src/main/java/io/heckel/ntfy/db/Database.kt#L145>), [Database.kt](<app/src/main/java/io/heckel/ntfy/db/Database.kt#L621>).
- Poll сворачивает события по sequence/timestamp и не продвигает курсор для clear/delete в этом коде: [Poller.kt](<app/src/main/java/io/heckel/ntfy/msg/Poller.kt#L33>).

Обязательный минимум для устойчивого failover: последовательная обработка событий логического сервера, атомарные dedup/sequence/cursor, dispatch только после фактически успешной вставки. Возвращать из DAO insert результат, использовать правильный ключ подписки для dedup, согласовать с lookup Worker, который пока принимает только notification ID. Poll и instant должны пользоваться общим механизмом commit и не продвигать общий курсор в обход последовательности.

Для надёжного восстановления нескольких тем предпочтителен отдельный подтверждённый курсор stream-группы, продвигаемый в порядке обработки, а не вычисляемый по `MAX(timestamp)` разных тем. При изменении состава тем нужен протокол без окна потери: до catch-up зафиксировать replay-барьер старого потока, догнать новые темы по их собственным курсорам и открыть объединённый stream с зафиксированного барьера с dedup. Не использовать более поздний курсор другой темы, который мог продвинуться во время catch-up. Если сервер не может однозначно применить такой барьер к новому набору тем, использовать консервативный replay доступного cache (`since=all`) с dedup и учитывать его объём/лимиты. Простое «poll новой темы, затем открыть stream с самым свежим курсором» оставляет окно потери между двумя запросами. Проверить сообщение новой темы, пришедшее именно в этом окне.

Сериализация commit сама по себе также не защищает от устаревшего poll: он может скачать старый message, завершиться после stream update/delete и вернуть sequence в старое состояние. Нужен согласованный порядок получения snapshot и live-событий либо сохранённое состояние последней применённой версии sequence, включая tombstone для delete/clear, с правилом отклонения более старых событий. Нельзя сравнивать случайные message ID лексикографически или считать секундный timestamp полным порядком при равных значениях. Для MVP с одной долгоживущей подпиской практичнее не запускать независимый poll её тем: запрос обновления проводить через управляемый reconnect/replay, а poll отключённой instant-подписки сериализовать с её запуском. Более общий параллельный snapshot/live протокол требует отдельного проекта. Обязательно проверить задержанный poll после более нового stream update/delete/clear.

Это отдельная часть реализации с миграцией, если курсор/состояние sequence решено хранить в БД; номера 19/20 выше относятся к auth/profile, а дополнительное изменение схемы нужно согласовать до выпуска 20 либо вынести в 21.

Не обещать exactly-once доставку: replay и перекрывающиеся poll возможны, а серверный cache ограничен. При отсутствии cache сообщения за разрыв могут быть потеряны независимо от качества failover. Критерий приёмки — отсутствие потерь в пределах сохранённого сервером журнала и отсутствие повторных пользовательских уведомлений при replay обычного message; clear/delete также должны применяться идемпотентно.

## 7. Другие пути, которые нужно обновить

### 7.1. Poll, auth и публикация

[ApiService.kt](<app/src/main/java/io/heckel/ntfy/msg/ApiService.kt>) должен принимать логический сервер и выбирать адрес через общий resolver. Если stream уже выбрал рабочий endpoint, короткие операции используют его, пока он пригоден; при отсутствии активного endpoint безопасные чтения выполняются последовательно по списку. Состояние выбора хранится совместно с координатором; параллельные poll не должны каждый запускать полный независимый поиск и менять activeEndpoint устаревшими результатами.

[PollWorker.kt](<app/src/main/java/io/heckel/ntfy/work/PollWorker.kt#L32>) получает `baseUrl/topic` в WorkManager inputData. При сохранении canonical key этот формат можно оставить, разрешая legacy aliases перед lookup. Если перейти на `subscriptionId`, добавить чтение прежних inputData для уже запланированных работ; обновить версию/replacement периодической работы согласно комментарию Worker. Не потерять отложенные задания при обновлении приложения.

`checkAuth` не должен превращать сетевой отказ LAN в сообщение «неверный токен», не попробовав WAN. Если все маршруты недоступны — ошибка подключения, если есть только отказы доступа — ошибка ACL/credentials. Проверка успешного `GET /` или ping не заменяет реального открытия защищённой темы.

Публикация — операция с побочным эффектом. Хотя используется HTTP PUT, сервер создаёт уведомление; после отправки тела и потери ответа повтор на WAN может опубликовать дубль. Поэтому автоматический failover безопасно использовать для выбора endpoint **до отправки**; после неоднозначного результата сообщать «Сервер мог принять сообщение; проверьте историю перед повтором». Не повторять загрузку файла автоматически, если body одноразовый или частично прочитан. Аналогично для update/delete/HTTP actions: политика повтора зависит от семантики, не только от HTTP метода.

### 7.2. Вложения, иконки, произвольные actions

[DownloadAttachmentWorker.kt](<app/src/main/java/io/heckel/ntfy/msg/DownloadAttachmentWorker.kt#L65>) и [DownloadIconWorker.kt](<app/src/main/java/io/heckel/ntfy/msg/DownloadIconWorker.kt>) выбирают credentials, headers и TLS по `extractBaseUrl(resourceUrl)`. После добавления профиля lookup origin должен находить явно связанный профиль, иначе Bearer для canonical key не будет найден для LAN alias.

В существующем `extractBaseUrl` также есть ошибка нормализации: он отбрасывает любой порт 80/443 независимо от scheme, так что `https://host:80` теряет нестандартный для HTTPS порт: [Util.kt](<app/src/main/java/io/heckel/ntfy/util/Util.kt#L82>). При переходе на resolver вычислять origin через `HttpUrl`, сохраняя порт, если он не стандартный именно для данной scheme. Это важно для корректного выбора credentials, headers и TLS.

Скачиваемый URL приходит из сообщения и может быть внешним. Правила:

1. Внешний origin вне настроенных endpoint — не наследовать токен подписки и не заменять его host на LAN/WAN.
2. Для собственного ntfy `/file/...` с origin из явного списка можно подставлять выбранный endpoint, сохраняя path/query и проверяя принадлежность ресурса. Общий файл/cache должен быть тем же на обоих маршрутах.
3. Для произвольного icon URL подстановка host не должна происходить только из-за одинаковой подстроки домена. Сравнивать нормализованный origin целиком: scheme + host + port.
4. При отказе в середине скачивания нельзя дописывать полный ответ другого URL поверх частичного файла без корректного resume; проще очистить частичный результат и перезапустить безопасный GET в рамках лимитов.
5. Redirect на другой origin повторно проверять; секреты и mTLS не должны уходить на неразрешённый хост.

[UserActionWorker.kt](<app/src/main/java/io/heckel/ntfy/msg/UserActionWorker.kt#L79>) сейчас не наследует `User`/custom headers: использует только headers самого action. Сохранить это правило; не внедрять token автоматически во все actions. При этом TLS client выбирается по origin action, поэтому mTLS на известный origin уже может использоваться — учитывать это в политике доверия. Автоматический failover произвольных action URL не вводить.

### 7.3. TLS и сертификаты

LAN и WAN могут иметь разные сертификаты. `HttpUtil.*Client(context, endpointUrl)` должен получать настройки именно endpoint; pin и mTLS не копировать между адресами автоматически. Смена сертификата любого endpoint увеличивает revision его профиля, даже если canonical key другой. Это касается также custom headers.

В [CertUtil.kt](<app/src/main/java/io/heckel/ntfy/util/CertUtil.kt#L51>) есть связанный дефект: при ошибке разбора сохранённого pin выбирается system trust, но `hostnameVerifier`, разрешающий имя, всё равно включается по факту `pinnedCert != null`. Для новой схемы не переносить такое поведение: невалидный pin должен завершать попытку ошибкой конфигурации/TLS; обход hostname допустим только после успешной проверки конкретного pin в рамках существующей политики. Ошибка чтения PKCS#12 тоже не должна молча превращать обязательный mTLS в обычное подключение. Это адресная доработка затрагиваемого слоя, не предложение отключить TLS-проверку.

### 7.4. UnifiedPush, Firebase и внешние ссылки

[Distributor.kt](<app/src/main/java/io/heckel/ntfy/up/Distributor.kt>), [BroadcastReceiver.kt](<app/src/main/java/io/heckel/ntfy/up/BroadcastReceiver.kt#L78>) и [LinkActivity.kt](<app/src/main/java/io/heckel/ntfy/up/LinkActivity.kt>) работают с обычными topic URL. UnifiedPush endpoint выдаётся внешнему приложению/серверу; там должен быть **один публично доступный адрес**, не `LAN;WAN` и не текущий активный LAN. Для этого и нужен `publicBaseUrl`. Его изменение может потребовать перерегистрации UP endpoint у потребителей; локальное переключение LAN/WAN не должно инициировать её.

Ссылки для копирования/публикации из UI и deep links также остаются одиночными URL. Входящий URL одного из aliases сопоставлять canonical key для поиска существующей подписки, чтобы не создавать второй набор тем.

В [FirebaseService.kt для play](<app/src/play/java/io/heckel/ntfy/firebase/FirebaseService.kt>) и логике добавления/backup есть специальное сравнение с `app_base_url`. Сохранить FCM для встроенного публичного сервера; пользовательский домашний профиль использует foreground JSON/WS. Нельзя считать его FCM-совместимым лишь потому, что среди альтернативных endpoint есть строка встроенного URL. Проверить оба flavor; [fdroid FirebaseMessenger](<app/src/fdroid/java/io/heckel/ntfy/firebase/FirebaseMessenger.kt>) остаётся заглушкой.

## 8. Порядок реализации и состав изменений

| Этап | Изменения | Условие завершения |
| --- | --- | --- |
| 1. Token отдельно | `User`, миграция 18→19, builder, UI users/login, reconnect revision, backup DTO | Basic и anonymous сохранились; Token работает во всех API/WS; секрет не отображается |
| 2. Профиль и настройки | `ServerProfile/Endpoint`, миграция 19→20, parser, Repository/DAO, default profile, редактор адресов | Старые данные дают один endpoint; изменение порядка не меняет подписки |
| 3. Одна попытка транспорта | Отделить retry от JSON/WS, отмена handshake/execute, готовность, закрытие с ожиданием | Остановленная попытка не вызывает callback новой сессии |
| 4. Координатор | Последовательный обход, общий backoff, generation, service lifecycle/network callback | LAN/WAN работают с одной подпиской и одной активной попыткой |
| 5. Целостность обработки | Сериализация входа, транзакционный dedup/cursor, согласование poll | Replay и переключение не дублируют пользовательские уведомления и не пропускают cache |
| 6. Остальные потребители | Publish/Share/download/deep links/UP/FCM/TLS/backup v2 | Ни один путь не получает строку списка вместо URL, секреты не уходят внешним адресатам |
| 7. Проверка на машине разработки | Схемы/миграции, unit/integration, оба flavor, реальные переходы сетей | Выполнена матрица ниже; только после этого выпуск |

Основные существующие места изменений перечислены выше. Новые предлагаемые файлы: `service/FailoverConnection.kt`, `service/EndpointAttempt.kt`, `msg/ServerResolver.kt`, `ui/ServerProfileFragment.kt` и тесты parser/coordinator/migrations. Названия и размещение можно уточнить при реализации; в текущем дереве этих файлов ещё нет.

Не ограничиваться изменением default-диалога: [BaseUrl.kt](<app/src/main/java/io/heckel/ntfy/ui/BaseUrl.kt>), [AddFragment.kt](<app/src/main/java/io/heckel/ntfy/ui/AddFragment.kt>), [ShareActivity.kt](<app/src/main/java/io/heckel/ntfy/ui/ShareActivity.kt>) и [DetailActivity.kt](<app/src/main/java/io/heckel/ntfy/ui/DetailActivity.kt>) тоже принимают/показывают URL. В них выбирать профиль либо разрешать одиночный URL в профиль. Не заставлять все поля URL принимать `;`: поля внешних ссылок и файлов должны оставаться одиночными.

Минимальный демонстрационный прототип возможен быстрее: custom Bearer + профиль endpoint + coordinator только для instant. Но его нельзя считать завершённой функцией, пока poll/auth/публикация и backup используют прежний literal URL, а shutdown допускает гонки.

## 9. План проверки без установки SDK сейчас

В этой работе выполнены чтение кода, сверка ссылок и статическая проверка документа. Ниже — **будущие** проверки реализации; отметок «тесты прошли» для приложения нет. Существующий [TESTING.md](<TESTING.md>) содержит только общие ручные сценарии и не покрывает эту матрицу.

### 9.1. Модульные проверки

| Область | Сценарии и ожидаемый результат |
| --- | --- |
| Parser списка | Один URL; LAN/WAN/третий URL; пробелы у разделителя; trailing `/`; повторы после нормализации; IPv6; нестандартный порт; пустой элемент/двойной `;;`; path/query/fragment/userinfo; порядок неизменен |
| Authorization | Basic UTF-8 как прежде; Bearer ровно один; anonymous без auth; пустой/неизвестный тип отклонён; CR/LF отклонены; `Authorization` разных регистров конфликтует с credential |
| UI credentials | Создание/редактирование/удаление обоих типов; пустое поле сохраняет старый секрет только того же типа; смена типа требует новый; токен нигде не появляется в summary/log |
| Revision | Изменение токена, типа, пароля, порядка/состава endpoint, headers или TLS меняет desired snapshot; повторное сохранение без изменения не создаёт лишних reconnect |
| Coordinator | Fake transport записывает порядок; первый ready удерживается; следующий не запущен; отказ первого сразу открывает второй; полный отказ даёт одну паузу; retry/network прерывает паузу |
| Завершение | Cancel во время DNS/execute/WS handshake; поздние onOpen/onMessage/onFailure не меняют новое поколение; stop во время refresh не открывает сокет |
| Replay | Message replay не вызывает второй dispatch; clear/delete повторяемы; poll одновременно со stream не повреждает cursor/sequence |
| Backup | v1→новый Basic; v2 round-trip; неизвестная версия отклонена до записи; export без секретов исключает token/пароль/custom secrets/P12; конфликт import не создаёт частичную конфигурацию |

Координатор удобнее проверять чистым Kotlin с fake endpoint attempts и управляемым временем; не завязывать его алгоритм на Android Context/AlarmManager. HTTP/WS адаптеры позднее проверить MockWebServer версии, согласованной с используемым OkHttp. В текущем [app/build.gradle](<app/build.gradle#L89>) нет настроенных зависимостей этих тестов — их добавление является частью будущей реализации.

### 9.2. Миграции и интеграция

На машине с SDK проверить Room upgrade реальных/тестовых БД 18→19→20 и прямой upgrade 18→20 через цепочку; проверить таблицы, defaults, индексы, отсутствие потерь подписок/паролей/истории. Отдельно — импорт legacy default из SharedPreferences и старого UP preference. Схемы 19/20 генерировать инструментами проекта и сравнивать с миграциями, не объявлять вручную написанный JSON доказательством совместимости.

На тестовом ntfy и proxy проверить `/<topic>/auth`, poll, публикацию, JSON stream и WS с Basic/Token/anonymous, а также отозванный и недействительный токен. 401 и 403 классифицируются отдельно от сетевого отказа; 404 anonymous-legacy fallback работает только без любого Authorization. Сам факт успешного builder-теста не доказывает поддержку токенов сервером.

### 9.3. Реальные сетевые сценарии

1. Оба адреса доступны дома: выбран LAN, WAN-подписка не открывается; несколько тем идут через один transport.
2. Вне дома LAN отказывает/таймаутится: WAN подключается после ограниченного ожидания первой попытки, без backoff между адресами.
3. Дома пропал только маршрут до LAN, default network не изменился: после обнаружения потери выполняется failover. Измерить реальную задержку с JSON read timeout и WS ping; не обещать мгновенное обнаружение silent blackhole.
4. WAN активен, телефон подключился к домашней Wi-Fi: callback инициирует последовательное закрытие WAN и новый обход с LAN; сообщения за разрыв приходят из cache.
5. Домашняя Wi-Fi без Интернета: LAN работает, если сеть реально используется Android; при mobile default зафиксировать необходимость отдельной network-binding доработки.
6. Все адреса недоступны: один общий backoff, ограниченный расход батареи, корректный общий outage-clock и причины по адресам.
7. LAN отвечает HTML 200, рвёт поток сразу после open, возвращает 401, имеет неверный сертификат: ни один случай не блокирует проверку следующего адреса бесконечно.
8. Нормальное WS закрытие, JSON EOF, stop сервиса, перезапуск процесса, быстрые Wi-Fi↔mobile переходы, режим полёта, Doze, запрет exact alarms: нет зависших состояний и лишних подписок.
9. Вложения со своего backend доступны через alias; внешние icon/attachment/action не получают token профиля; cross-origin redirects не передают secrets/mTLS.
10. Публикация с потерей ответа не повторяется автоматически на WAN; UI сообщает неоднозначность, загрузка не повреждается повторным чтением body.
11. UP выдаёт публичный одиночный URL; смена локального activeEndpoint не меняет UP endpoint. Play FCM и F-Droid foreground сохраняют своё поведение.
12. Смена порядка адресов/токена/сертификата при активной подписке создаёт ровно одну новую актуальную попытку и сохраняет историю/notification ID.

## 10. Источники и пределы уверенности

Основные доказательства текущего поведения — локальные исходники, ссылки на них приведены в каждом разделе. Выводы относятся к этому дереву и baseline `e850165`; серверные исходники и работа приложения на устройстве не проверены.

Внешние источники, просмотренные при анализе:

- [ntfy: Access tokens](https://docs.ntfy.sh/publish/#access-tokens) и [исходный текст официальной документации](https://raw.githubusercontent.com/binwiederhier/ntfy/main/docs/publish.md): подтверждают Bearer для публикации/подписки и альтернативу с пустым Basic username. Текст большого HTML-ответа обрезался до раздела токенов, поэтому нужный раздел дополнительно извлечён из официального Markdown.
- [ntfy: Subscription API](https://docs.ntfy.sh/subscribe/api/): JSON stream, WS, служебное `open`, `since`, несколько тем. Возможности конкретного установленного сервера всё равно требуют проверки.
- [OkHttp Request.Builder](https://lysine.dev/okhttp/5.x/okhttp/okhttp3/-request/-builder/index.html) и [newWebSocket](https://lysine.dev/okhttp/5.x/okhttp/okhttp3/-web-socket/-factory/new-web-socket.html), полученные через Context7: `header` заменяет значение, `addHeader` добавляет; WS подключается асинхронно и требует закрытия/отмены. Для запрошенной `5.3.2` индексированной версии не было, сервис предоставил текущие справочные материалы. Примеры необходимо проверить компиляцией именно с зависимостями проекта.

Рекомендуемая архитектура — постоянный canonical key, отдельный упорядоченный набор endpoint и общий координатор одной активной подписки. Она позволяет добавить LAN → WAN без двух подписок, не меняя историю тем при каждом переключении; основная сложность находится в lifecycle, отмене и курсорах, а не в синтаксисе поля настроек.
