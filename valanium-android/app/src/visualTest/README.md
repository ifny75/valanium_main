# Визуальная проверка Valanium на Android

Сценарий `MessengerDeviceTest` работает с отдельным приложением `app.valanium.qa.visual`.
В нём используются вымышленные контакты и сообщения в памяти. Сценарий меняет
настройки языка, темы и разрешения снимков экрана только в этом пакете.
Обычный набор инструментальных тестов по-прежнему собирается с `-PisolatedTest`.

Подключите разблокированное устройство arm64 с экранной клавиатурой.
В каталоге `valanium-android` выполните команды ниже. Команда `pm set-permission-flags`
отключает запрос уведомлений в тестовом пакете на Android 13 и новее.
На более ранних версиях Android её пропустите.

```powershell
.\gradlew.bat -PisolatedTest=visual :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm set-permission-flags app.valanium.qa.visual android.permission.POST_NOTIFICATIONS user-set user-fixed
adb shell am instrument -w -e class app.valanium.MessengerDeviceTest app.valanium.qa.visual.test/android.test.InstrumentationTestRunner
```

Снимки `remake-*.png` сохраняются в `/sdcard/Android/data/app.valanium.qa.visual/files/`.
Проверяются поиск, вкладки, счётчик, размеры времени и голосового сообщения,
расположение строки ввода над клавиатурой и запуск с остановкой двухсекундной записи тишины.

По умолчанию видны инициалы и однотонное изображение. Для проверки с фотографиями
перед запуском теста можно загрузить JPEG или PNG в этот каталог под именами
`visual-fixture-0`, `visual-fixture-2`, `visual-fixture-3`, `visual-fixture-4`,
`visual-fixture-5`, `visual-fixture-6`, `visual-fixture-8`, `visual-fixture-9` и
`visual-fixture-cafe`. Последний файл отображается как фотография в сообщении.
Снимки и фотографии не входят в APK.
