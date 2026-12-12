# Proxy configuration

Start and stop the service in **Overview**. Open **Settings → Proxy configuration** to edit the proxy. Changes to filters and managed devices are part of the same draft. Return to the configuration screen and save it when you finish.

## Connect Home Assistant

Home Assistant connects directly to the phone using its IP address, ESPHome API port and encryption key. Find the key under **Identity & connection** and select **Copy key**.

| Setting                    | What it controls                                                                                                                            |
| -------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------- |
| ESPHome node name          | Identifies the node in the ESPHome API and mDNS discovery. Use a unique name for each proxy, using letters, digits, hyphens or underscores. |
| Friendly name              | The display name Home Assistant shows for the node.                                                                                         |
| API port                   | The TCP port that Home Assistant connects to. The default is `6053`.                                                                        |
| Bluetooth MAC address      | The identity the proxy reports to Home Assistant. The app generates a stable, locally administered address for this phone.                  |
| ESPHome API encryption key | The app generates a 32-byte, Base64-encoded key for Noise encryption. You can copy it, supply your own, or clear it to use plaintext.       |

Under **Network discovery**, **Automatic** announces the proxy as `_esphomelib._tcp.local` on the network Android selects. Choose **Preferred network order** and put VPN first to use WireGuard when available. The remaining transports act as fallbacks in list order. You can also restrict discovery to Wi-Fi or cellular, or disable mDNS altogether. For a routed network where discovery packets do not reach Home Assistant, add the phone by IP address and API port. [ESPHome setup in Home Assistant](https://www.home-assistant.io/integrations/esphome/).

Restart the proxy after changing the API port or encryption key, then update the connection details in Home Assistant.

## Scan while the phone is locked

With the screen on and unlocked, the phone can discover nearby devices broadly while Home Assistant is subscribed to advertisements. You can switch to another app. The proxy keeps its foreground service, notification and partial wake lock active.

When the phone locks, Android can suppress broad scans. Save an exact target so the proxy can use Android’s hardware scan filters for that device.

1. In **Proxy configuration → Managed devices**, add the device’s exact Bluetooth MAC address or advertised name.
2. Enable lock-screen scanning for that device, return to **Proxy configuration**, and save.
3. With Home Assistant connected, lock the phone and check that the device continues to update.

**Learn targets automatically.** If you have several devices with a common name or address pattern, add an enabled rule in **Advertisement filters**. Turn on **Auto-add matched devices** in **Managed devices**, save, and restart the proxy to load the new rule. Keep the screen on with the proxy connected until the devices advertise. Matching advertisements add exact MAC addresses to the target list for future locked scans. Learning requires at least one enabled filter.

**Choose what to forward.** Each advertisement rule can match a MAC regex, a name regex and a minimum signal strength (RSSI). All conditions in a rule must match. An advertisement passes if any enabled rule matches. With no enabled rules, all advertisements are eligible for forwarding. For example, a name regex of `^Garden` matches devices whose advertised names begin with “Garden”.

**Keep the service running.** Under **Settings → Android setup**, check permissions and the battery settings. Use unrestricted battery usage for continuous operation. Xiaomi devices may also offer **Autostart** and **No restrictions** controls. Enable **Start on boot** to bring the service back after a reboot.

On Android 10 and 11, the app requests background location so the proxy can scan for BLE devices when started in the background, including after a reboot. On Android 11, tap **Grant permissions** and allow location while using the app. Then tap **Allow background scanning** and choose **Allow all the time** in Android settings.

## Use the Quick Settings tile

On Android 7.0 and later, add **BLE Proxy** from the edit menu in Android Quick Settings. Tap it once to start the proxy, and tap it again to stop. A long press opens the dashboard. On Android 5 and 6, use the switch in **Overview**.

On Android 11 and later with **While using the app** location access, a tap briefly shows **Starting BLE proxy…**. Android needs a visible app to start a service with the location access used for BLE scanning. The startup screen closes automatically once Android grants the service that access. On the first tap, grant any requested permissions to continue. Reopen the shade to see **Running** or **Stopped**, even if you have disabled notifications.

## Pair a device that needs a PIN

Pair the device on the phone and complete Android’s PIN or passkey dialog. The proxy reuses the stored bond on reconnect. For a device that requires pairing at connection time, enter its exact MAC address in **Managed devices**, enable **Auto-pair device**, save, and restart the proxy. Android then requests a bond as soon as the proxy connects.

The proxy supports GATT service discovery, characteristic and descriptor reads and writes, and notifications. It also supports pair, unpair and clear-cache requests. The result of these operations depends on the phone’s Bluetooth stack. [GATT connection design notes](GATT_CONNECTION_GUIDELINES.md).

## Tune scanning and forwarding

| Control                            | Default   | Effect                                                                                                                                                           |
| ---------------------------------- | --------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Scanner mode                       | Passive   | Passive uses Android’s low-power scan mode. Active uses low latency for faster discovery.                                                                        |
| Advertisement flush interval       | 100 ms    | How often the proxy sends queued advertisements to connected clients.                                                                                            |
| Advertisement deduplication window | 10,000 ms | Limits repeat discovery advertisements from the same address. Active GATT connections bypass this window. Set to `0` to disable.                                 |
| Discovery throttle interval        | 10,000 ms | Limits how frequently the same address is forwarded during discovery. A device unseen for 30 minutes qualifies for immediate rediscovery. Set to `0` to disable. |
| Watchdog check interval            | 10,000 ms | How often the scanner checks for a stall.                                                                                                                        |
| Low-rate checks before restart     | 3         | Consecutive poor-health samples that trigger scanner recovery.                                                                                                   |

For fans and lights controlled by raw advertising packets, enable the optional `ble_adv` feature in **Integrations & logging**. [BLE advertisement proxy setup](BLE_ADV.md).

## Logs and crash reports

Open **Logs** to inspect runtime events. Select **Errors** to narrow the view to likely failures, or **GATT packets** to isolate notification traces. Use **All events** to return to the full stream. Pause the display to read a busy log while collection continues. The menu lets you wrap long lines, copy the log, or clear it. The runtime history holds up to 5,000 entries in memory.

To record the device address, handle and byte count for each GATT notification, open **Proxy configuration → Integrations & logging** and enable **Verbose GATT packet logs**. It is off by default. Ordinary GATT state changes are logged either way.

If the app exits unexpectedly, reopen **Logs** and open the previous abnormal exit report. Copy or save the report before clearing it. The app keeps the latest report in local storage excluded from Android backups. It limits report size and redacts common secrets and device or network addresses. Java and Kotlin exceptions are captured on all supported versions. On Android 11 and later, the report can also include Android’s recorded reason for an unresponsive app, native crash, initialization failure, or memory-related termination.

## Back up or restore settings

A normal in-place app update keeps the settings already saved on the phone. For a backup or a move to another phone, open **Settings → Configuration backup → Export configuration**. The suggested filename is `ha-mobile-ble-proxy-config.json`. It contains the proxy identity, ESPHome API key, scanner and network settings, advertisement filters, and managed devices.

The current JSON format uses `"schemaVersion": 1` and a `settings` object. To restore an older v1 export, choose **Import configuration**, review the summary, and confirm to replace the phone’s saved configuration. Missing optional fields take their defaults. For example, an older backup without `bleAdvProxyEnabled` keeps BLE ADV off. A legacy `VPN` discovery mode with no explicit transport order becomes **Preferred network order** with VPN first, then Wi-Fi and cellular. The importer rejects unsupported schema versions.

**Sharing a configuration in a bug report.** Keep the original backup private. In a separate copy, remove the real `espHomeApiEncryptionKey` and replace identifying names, MAC addresses, and filter patterns as needed. If someone needs to import the copy to reproduce an encrypted connection, substitute a fresh test-only 32-byte Base64 key. An empty or omitted key selects plaintext on import. Runtime logs and crash reports are available separately under **Logs**.
