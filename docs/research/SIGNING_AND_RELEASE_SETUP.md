# ARETE Research · постоянная подпись и выпуск

Эту процедуру выполняет владелец после отдельного согласования этапа №2.1B. До первой пользовательской установки выберите постоянный ключ пакета `io.github.chartedkey.arete.research`. При штатном обновлении Android проверяет пакет и сертификат. Обычная смена сертификата не сохраняет возможность обновления поверх установленной версии.

## 1. Подготовьте постоянные ключи

На доверенном компьютере откройте локальный каталог вне репозитория и синхронизируемых папок. Создайте два независимых пароля в менеджере паролей. Следующие команды интерактивны и оставляют закрытый материал в подготовленном каталоге.

```bash
umask 077
keytool -genkeypair -storetype PKCS12 -keystore arete-research-apk.p12 \
  -alias arete-research -keyalg RSA -keysize 3072 -validity 12000 \
  -dname "CN=ARETE Research"
keytool -exportcert -storetype PKCS12 -keystore arete-research-apk.p12 \
  -alias arete-research -file arete-research-apk-cert.der
openssl dgst -sha256 arete-research-apk-cert.der

openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:prime256v1 \
  -aes-256-cbc -out arete-research-metadata.pem
openssl pkey -in arete-research-metadata.pem -pubout -outform DER \
  -out arete-research-metadata-spki.der
openssl dgst -sha256 arete-research-metadata-spki.der
```

Первый отпечаток идентифицирует сертификат APK. Второй идентифицирует публичный ключ метаданных. Зафиксируйте их из независимого доверенного канала. Согласуйте стабильный `keyId`, например `research-index-1`. В клиенте требуется закрепить SHA‑256 сертификата и публичный SPKI P‑256 под этим `keyId`. Проверьте APK на чистой установке с этой конфигурацией. Публичный ключ и отпечатки доступны для ревью. Тестовые корни остаются вне пользовательского APK.

Держите по две зашифрованные резервные копии обоих закрытых ключей в отдельных доверенных местах. Храните пароли отдельно от копий. Запишите alias, keyId, отпечатки и владельцев доступа. Проверьте, что чистая машина читает каждую копию и получает те же отпечатки. Проверку возможности подписи выполняйте на синтетическом артефакте без публикации.

## 2. Настройте защищённую среду релиза

1. Создайте отдельное GitHub Actions Environment, например `research-release`. Ограничьте разрешённые ветки или защищённые теги и добавьте подтверждение владельцем, если тариф и настройки GitHub поддерживают нужные правила. Обычный CI PR оставьте с `contents: read`.
2. В Secrets этого Environment задайте `RESEARCH_APK_STORE_B64`, `RESEARCH_APK_STORE_PASSWORD`, `RESEARCH_APK_KEY_ALIAS`, `RESEARCH_METADATA_KEY_B64` и `RESEARCH_METADATA_KEY_PASSWORD`. Значения B64 предназначены для транспорта. Шифрование обеспечивают хранилища ключей и Secrets. Для автоматизации используйте закрытый ввод и временные файлы с минимальными правами.
3. Храните публичные отпечатки и `keyId` в проверяемой конфигурации. Фиксируйте версии JDK, Gradle, AGP, Android SDK, Actions и исходный commit. Подпись и публикация доступны только доверенному запуску. Исключите выдачу секретов PR, попадание ключей в логи, кэш и артефакты. Стирайте временные файлы после каждой попытки.
4. Ограничьте `contents: write` этапом публикации. Защитите теги `research-test-v*`, `research-stable-v*` и ветку `research-update-index` от произвольной перезаписи. Дайте операции публикации обоих каналов общую группу сериализации. Ведите единый реестр уже использованных кодов, тегов и SHA‑256. При неполном чтении реестра выпуск блокируется. [Правила GitHub Environments](https://docs.github.com/en/actions/deployment/targeting-different-environments/managing-environments-for-deployment)

## 3. Выпустите APK, затем объявите его в индексе

1. Выберите канал. Stable использует обычный публичный релиз и тег `research-stable-v<VERSION>`, Test использует публичный pre-release и тег `research-test-v<VERSION>`. Новый APK всегда получает `versionCode` выше всех ранее опубликованных Test и Stable. Имя файла в обоих каналах — `ARETE-Research-<VERSION>.apk`.
2. Соберите APK с постоянным ID. Проверьте разрешения, библиотеки, лицензии и их уведомления, ресурсы, журналы и сопутствующие файлы. Убедитесь в отсутствии секретов, персональных данных, закрытого Samsung SDK и экспериментальных приватных компонентов.
3. Подпишите APK постоянным ключом и выполните `apksigner verify --verbose --print-certs`. Сверьте сертификат, `applicationId`, `versionName`, `versionCode`, `minSdk`, размер и SHA‑256. Сохраните исходный commit и проверенные значения.
4. Опубликуйте релиз с неизменяемым APK и повторно скачайте его по точному публичному адресу, который использует клиент. Сверьте байты и сертификат. Включите неизменяемость GitHub Releases там, где она доступна. Ошибка на этом шаге оставляет индекс на прежней записи. [Неизменяемые релизы GitHub](https://docs.github.com/en/code-security/supply-chain-security/understanding-your-software-supply-chain/immutable-releases)
5. Сформируйте UTF‑8 payload версии 1 из проверенных значений. Увеличьте `feedSequence` канала. Время истечения должно наступать после выпуска индекса и не позже 30 дней от `issuedAt`. Оставьте временной запас на обновление срока. Размер огибающей ограничен 48 КиБ. Подпишите точные байты, закодируйте payload и подпись Base64URL без дополнения и вложите в JSON-огибающую. [Поля и порядок проверки](UPDATE_ENGINE_REQUIREMENTS.md#3-манифест-и-предустановочные-проверки)

```bash
openssl dgst -sha256 -sign arete-research-metadata.pem -out payload.sig payload.json
openssl pkey -pubin -inform DER -in arete-research-metadata-spki.der -out metadata-public.pem
openssl dgst -sha256 -verify metadata-public.pem -signature payload.sig payload.json
python3 - research-index-1 payload.json payload.sig stable.json <<'PY'
import base64
import json
import sys
from pathlib import Path
key_id, payload, signature, output = sys.argv[1:]
def encoded(path):
    return base64.urlsafe_b64encode(Path(path).read_bytes()).rstrip(b"=").decode("ascii")
envelope = {"envelopeVersion": 1, "keyId": key_id,
            "payloadBase64Url": encoded(payload), "signatureBase64Url": encoded(signature)}
Path(output).write_text(json.dumps(envelope, separators=(",", ":")), encoding="utf-8")
PY
```

6. Атомарно добавьте новый коммит в публичную ветку `research-update-index` с `stable.json` или `test.json` в её корне. После обновления проверьте подпись и содержимое по `https://raw.githubusercontent.com/Chartedkey/ARETE/research-update-index/<stable|test>.json`. GitHub раздаёт подписанный индекс и опубликованный APK. Отдельный сервер и токен в приложении не нужны. Продление окна действия возможно новым подписанным индексом с большим sequence и тем же APK. CDN может временно отдавать прежний подписанный индекс. Устройство с уже принятым большим sequence отвергнет его.
7. Подтвердите обновление на устройстве штатным интерфейсом Android с включённым Play Protect. Сверьте версию, историю, оригиналы и настройки. При ошибке публикуйте исправление новым тегом и более высоким кодом. Сохраните прежние байты и историю ветки индексов.

## 4. Восстановите выпуск при смене среды

На новой доверенной машине восстановите из резервной копии оба закрытых ключа во временный защищённый каталог. Сверьте отпечатки из независимого реестра, alias, публичный SPKI и ранее использованный `versionCode`. Перенесите доступ к защищённому Environment и повторите тестовую подпись и проверку без публикации. Проверьте, что закрытые файлы отсутствуют в Git, артефактах и логах, затем удалите временные копии. При утрате ключа APK остановите выпуск до решения владельца о допустимой Android lineage или переносе в отдельное приложение. При утрате ключа метаданных потребуется доверенный переход, согласованный до его активации. Произвольный новый ключ через сетевой индекс клиентом не принимается.
