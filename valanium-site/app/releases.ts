/**
 * Что именно раздаётся с сайта.
 *
 * Один источник на все страницы: раньше номера версий стояли по месту, и
 * страница канала уже успела сослаться на сборку, которой на сервере нет.
 * Файлы лежат в /opt/valanium-releases и раздаются nginx по /downloads/.
 */
export const RELEASES = {
  windows: { version: '0.13.31', size: '16,3 МБ', file: '/downloads/Valanium-0.13.31.exe' },
  android: { version: '0.7.33', size: '9,3 МБ', file: '/downloads/Valanium-0.7.33.apk' },
};
