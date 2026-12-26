# Доступ к серверу с эмулятором (Android)

Сервер с эмулятором — отдельная машина, не та, где живёт сервер чата.

- Хост: `179.253.179.240` (`tomato-coal.xytor.cloud`)
- Пользователь: `root`
- Ключ: `~/.ssh/hydra_emu` (ed25519, без пароля)
- Публичный ключ:
  `ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAICCIcBJXXgz8O5jMTxmIlDB8ezEIGSaN0IM3brhsuXdE freebuff-emu-2026-12-26`

Подключение:

```bash
ssh -i ~/.ssh/hydra_emu root@179.253.179.240
```

## Если ключ потерян

Ключ лежит вне репозитория (в домашнем каталоге агента) и может пропасть после
перезапуска окружения. Тогда:

1. Создать новый ключ на своей стороне: `ssh-keygen -t ed25519 -N '' -f ~/.ssh/hydra_emu`.
2. Показать `~/.ssh/hydra_emu.pub` владельцу сервера и попросить добавить его.
3. Или выполнить на сервере от root:

```bash
mkdir -p /root/.ssh && chmod 700 /root/.ssh && printf '%s\n' '<содержимое .pub>' >> /root/.ssh/authorized_keys && chmod 600 /root/.ssh/authorized_keys && sort -u -o /root/.ssh/authorized_keys /root/.ssh/authorized_keys && echo KEY_ADDED
```

Приватный ключ в репозиторий не кладём.

## Эмулятор

- SDK: `/opt/android-sdk`, `adb` лежит в `/opt/android-sdk/platform-tools/adb`.
- Скрипт: `/usr/local/bin/hydra-emu.sh` (`status`, `list`, `start <avd> <port>`, `stop all`).
- AVD: `hydra-light-1` (API 30, x86_64), обычно порт `5554`, система systemd-юнит `hydra-emulator`.
- Правила: сначала `free -h; uptime; hydra-emu.sh status`; запускать только один
  эмулятор; после тестов `hydra-emu.sh stop all`.

Команды на сервере:

```bash
hydra-emu.sh status
/opt/android-sdk/platform-tools/adb devices
/opt/android-sdk/platform-tools/adb install -r /root/app-hydra-beta-<build>.apk
/opt/android-sdk/platform-tools/adb shell am start -n com.haligali.messenger/.ui.ChatsActivity
/opt/android-sdk/platform-tools/adb logcat -d | tail -200
hydra-emu.sh stop all
```

Для логина в приложении на эмуляторе нужен рабочий DNS: эмулятор запускать с
`-dns-server 8.8.8.8,1.1.1.1`.

## Сборка APK

APK по-прежнему берём только из GitHub Actions (`build-apk.yml`), на сервере
ничего не собираем.
