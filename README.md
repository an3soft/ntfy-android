# ntfy для Android

Это форк [официального Android-клиента ntfy](https://github.com/binwiederhier/ntfy-android) для [ntfy](https://github.com/binwiederhier/ntfy) ([ntfy.sh](https://ntfy.sh)). Он добавляет токенную авторизацию и профили для подключения к собственным серверам по нескольким адресам.

## Чем форк отличается от оригинала

- **Авторизация по токену.** В учётных данных выберите «Токен» и введите его значение без префикса `Bearer`. Вход по имени пользователя и паролю по-прежнему доступен.
- **Профили серверов и резервные адреса.** В разделе «Профили серверов» можно создать несколько профилей и для каждого задать упорядоченный список адресов через `;`, например `https://ntfy.home.arpa;https://push.example.org`. Клиент пробует адреса по порядку, пока не подключится. Все адреса одного профиля должны вести к одному и тому же серверу ntfy. Публичный URL для ссылок и UnifiedPush задаётся отдельно.
- **Список доверенных сертификатов для LAN и WAN.** В разделе «Управление сертификатами» → «Доверенные сертификаты» можно импортировать сертификат и явно привязать его к одному или нескольким HTTPS-адресам. Доверие к сертификату для WAN-адреса не распространяется на LAN-адрес автоматически. Если адреса предъявляют разные сертификаты, импортируйте их отдельно.
- **Диагностика подключения.** Приложение показывает адрес, который используется сейчас, а в копируемом отчёте об ошибке перечисляет проверенные адреса и причины сбоев, в том числе ошибки TLS.
- **Резервное копирование.** Экспорт сохраняет профили и порядок адресов. Можно создать копию без учётных данных. Если экспортировать секреты, они попадут в файл в открытом виде.

Используйте HTTPS для всех адресов профиля с учётными данными: по HTTP токен или пароль передаётся без шифрования. Подробнее о настройке — в [описании реализации](IMPLEMENTATION.md#настройка).

## Официальные сборки и сборка из исходников

Ссылки на [F-Droid](https://f-droid.org/packages/io.heckel.ntfy/), [Google Play](https://play.google.com/store/apps/details?id=io.heckel.ntfy) и [релизы исходного проекта](https://github.com/binwiederhier/ntfy-android/releases) ведут на официальные сборки, а не на сборки форка.

APK из релизов исходного проекта подписаны сертификатом с отпечатком SHA-256 `6e145d7ae685eff75468e5067e03a6c3645453343e4e181dac8b6b17ff67489d`. Этот отпечаток также опубликован в DNS TXT-записях `ntfy.sh` и не относится к сборкам форка.

Инструкции по сборке Android-клиента приведены в [документации исходного проекта](https://docs.ntfy.sh/develop/#android-app).

## Переводы

Переводы исходного Android-клиента ведутся в [Weblate](https://hosted.weblate.org/projects/ntfy/).

<a href="https://hosted.weblate.org/engage/ntfy/">
<img src="https://hosted.weblate.org/widgets/ntfy/-/multi-blue.svg" alt="Состояние переводов" />
</a>

## Лицензия

Исходное приложение создано [Philipp C. Heckel](https://heckel.io) и распространяется по лицензии [Apache License 2.0](LICENSE).

Благодарности авторам проектов и материалов:
* [RecyclerViewKotlin](https://github.com/android/views-widgets-samples/tree/main/RecyclerViewKotlin) (Apache 2.0)
* [Just another Hacker News Android client](https://github.com/manoamaro/another-hacker-news-client) (MIT)
* [Android Room with a View](https://github.com/googlecodelabs/android-room-with-a-view/tree/kotlin) (Apache 2.0)
* [Firebase Messaging Example](https://github.com/firebase/quickstart-android/blob/7147f60451b3eeaaa05fc31208ffb67e2df73c3c/messaging/app/src/main/java/com/google/firebase/quickstart/fcm/kotlin/MyFirebaseMessagingService.kt) (Apache 2.0)
* [Designing a logo with Inkscape](https://www.youtube.com/watch?v=r2Kv61cd2P4)
* [Foreground service](https://robertohuertas.com/2019/06/29/android_foreground_services/)
* [github/gemoji](https://github.com/github/gemoji) (MIT) — источник актуального файла [emoji.json](https://raw.githubusercontent.com/github/gemoji/master/db/emoji.json)
* [emoji-java](https://github.com/vdurmont/emoji-java) (MIT) — сокращённая версия встроена в приложение для работы с `emoji.json`
