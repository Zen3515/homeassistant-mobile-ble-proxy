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

Under **Network discovery**, **Automatic** announces the proxy as `_esphomelib._tcp.local` on the network Android selects. It waits while the default network has no usable IPv4 address. You can also restrict discovery to Wi-Fi or cellular, or disable mDNS altogether.

**For automatic VPN fallback**, choose **Preferred network order**, put VPN first, then enable Wi-Fi or any other networks you want to use, in order. If the VPN stops or the phone fails to send an announcement, the proxy tries the next enabled network. When the VPN returns, the proxy keeps the fallback active until it can send an announcement on the VPN. Failed sends trigger a retry after 5 seconds, with the delay doubling up to 60 seconds. Leave only VPN enabled to keep discovery on the VPN.

**If updates stop after a switch**, check **Overview → Traffic**. Discovery announces the phone's new address. An existing ESPHome connection cannot move between IP addresses. If the last subscriber disconnects, scanning resumes once Home Assistant reconnects and subscribes. Home Assistant must be able to reach the new address. If it only knows the VPN IP or multicast cannot reach it, [configure ESPHome in Home Assistant](https://www.home-assistant.io/integrations/esphome/) with a reachable address and the API port. A send error such as `ENETUNREACH` can affect discovery while an existing connection still works.

**Ads forwarded** counts an advertisement once when the proxy writes it successfully to at least one subscribed connection. This does not confirm that Home Assistant processed it.

**Connection timeouts.** Every five seconds, the proxy checks for clients that have spent at least 15 seconds completing the API handshake or writing one message. After 60 seconds without an incoming message it pings the client. If the client sends nothing back within 90 seconds, the proxy closes the connection. A quiet sensor alone does not trigger a disconnect. When a client disconnects a device, unsubscribes or leaves, the proxy keeps the Bluetooth link open if another client still uses it. The last client to leave releases the link.

Restart the proxy after changing the node name, friendly name, MAC address, API port or encryption key. Until then, discovery continues to announce the running server’s name and encryption mode, even when the network changes. The announcement identifies the Noise protocol without including the key. Update the connection details in Home Assistant as needed.

**Multiple clients.** Each client must connect to the Bluetooth device before reading or writing its characteristics. The proxy sends operation replies to the requester. Notifications go to the clients subscribed to that characteristic. When a client unsubscribes, the others can keep receiving updates.

## ESPHome compatibility

The proxy implements the Bluetooth subset of the [ESPHome 2026.12.3 native API](https://github.com/esphome/esphome/blob/2026.12.3/esphome/components/api/api.proto) and announces API 1.20. The version shown by discovery identifies the compatibility target. The Android app has its own release version.

Clients using API 1.15 or newer can request Bluetooth capabilities after Hello. Older clients still get the same Bluetooth MAC and feature flags in device info. Android does not offer exact BLE connection parameter control here, so the proxy leaves that flag off. The encryption key is managed on the phone. Remote requests to change or clear it return an unsuccessful result.

## Scan while the phone is locked

With the screen on and unlocked, the phone can discover nearby devices broadly while Home Assistant is subscribed to advertisements. You can switch to another app. The proxy keeps its foreground service, notification and partial wake lock active.

Android [stops unfiltered scans when the screen turns off](https://developer.android.com/reference/android/bluetooth/le/BluetoothLeScanner). With a saved target, the proxy can use Android’s [address or name filter](https://developer.android.com/reference/android/bluetooth/le/ScanFilter.Builder) to keep scanning. Delivery still depends on the phone and the device's broadcasts.

1. In **Proxy configuration → Managed devices**, enter a stable Bluetooth MAC address. When a MAC is present, the proxy matches it even if the device omits its name. For a device that changes addresses, leave the MAC blank and enter its exact advertised name. Only [scan results containing that name](https://developer.android.com/reference/android/bluetooth/le/ScanRecord) match. A nickname you assigned in Home Assistant has no effect. Multiple devices can broadcast the same name.
2. Enable lock-screen scanning for that device, return to **Proxy configuration**, and save.
3. With Home Assistant connected, lock the phone and check that the device continues to update.

**If updates still stop**, open **Overview → Scanner** while scanning is running. Home Assistant can override the app’s default. The proxy reports the running mode and saved default separately. Changing the default preserves a connected client’s override until it disconnects. For infrequent broadcasts, try **Active** in the phone’s ESPHome integration in Home Assistant as well as under **Proxy configuration → Scanner**. Active scanning can use more power. After unlocking, check **Logs** for `LOCKED_TARGETED` and the scan mode used while locked. If you set a separate name regex under **Advertisement filters**, that rule can still exclude packets without a name.

**Learn targets automatically.** If you have several devices with a common name or address pattern, add an enabled rule in **Advertisement filters**. Turn on **Auto-add matched devices** in **Managed devices**, save, and restart the proxy to load the new rule. Keep the screen on with the proxy connected until the devices advertise. Matching advertisements add exact MAC addresses to the target list for future locked scans. If you change the rules, learning pauses until the proxy loads them on restart. Existing targets keep their names and lock-screen settings.

Saving your edits preserves devices learned while the settings screen was open. If you added the same MAC manually, your entry takes priority. Importing a configuration replaces the entire list.

**Choose what to forward.** Each advertisement rule can match a MAC regex, a name regex and a minimum signal strength (RSSI). All conditions in a rule must match. An advertisement passes if any enabled rule matches. With no enabled rules, all advertisements are eligible for forwarding. For example, a name regex of `^Garden` matches devices whose advertised names begin with “Garden”.

**Keep the service running.** Under **Settings → Android setup**, check permissions and the battery settings. Use unrestricted battery usage for continuous operation. Xiaomi devices may also offer **Autostart** and **No restrictions** controls. Enable **Start on boot** to bring the service back after a reboot.

On Android 10 and 11, the app requests background location so the proxy can scan for BLE devices when started in the background, including after a reboot. On Android 11, tap **Grant permissions** and allow location while using the app. Then tap **Allow background scanning** and choose **Allow all the time** in Android settings.

## Use the Quick Settings tile

On Android 7.0 and later, add **BLE Proxy** from the edit menu in Android Quick Settings. Tap it once to start the proxy, and tap it again to stop. A long press opens the dashboard. On Android 5 and 6, use the switch in **Overview**.

On Android 11 and later with **While using the app** location access, a tap briefly shows **Starting BLE proxy…**. Android needs a visible app to start a service with the location access used for BLE scanning. The startup screen closes automatically once Android grants the service that access. On the first tap, grant any requested permissions to continue. Reopen the shade to see **Running** or **Stopped**, even if you have disabled notifications.

## Pair a device that needs a PIN

Pair the device on the phone and complete Android’s PIN or passkey dialog. The proxy reuses the stored bond on reconnect. For a device that requires pairing at connection time, enter its exact MAC address in **Managed devices**, enable **Auto-pair device**, save, and restart the proxy. Android then requests a bond as soon as the proxy connects.

The proxy supports GATT service discovery, characteristic and descriptor reads and writes, and notifications. It also supports pair, unpair and clear-cache requests. The result of these operations depends on the phone’s Bluetooth stack. [GATT connection design notes](GATT_CONNECTION_GUIDELINES.md).

The proxy runs one GATT operation at a time per Bluetooth link and allows up to 64 waiting requests. Further requests that expect a reply receive a busy error. If Android fails to report completion within 30 seconds, the proxy closes that link so clients can reconnect. This affects all clients sharing that device.

For a characteristic write without response, the proxy waits for Android to finish the write before starting the next operation. It logs failures locally and sends no write result to Home Assistant. This prevents a late result from being mistaken for the reply to the next request on the same handle.

Clearing the cache for a disconnected device temporarily uses one of the five Bluetooth connection slots. Wait for the result before reconnecting. If another client owns the link or an operation is in progress, a cache refresh can return a busy error.

## Tune scanning and forwarding

| Control                            | Default   | Effect                                                                                                                                                           |
| ---------------------------------- | --------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Scanner mode                       | Passive   | Passive uses Android’s low-power scan mode. Active uses low latency for faster discovery.                                                                        |
| Advertisement flush interval       | 100 ms    | How often the proxy sends queued advertisements to connected clients.                                                                                            |
| Advertisement deduplication window | 10,000 ms | Skips repeated data from the same address, even if the signal strength changes. Set to `0` to disable. |
| Discovery throttle interval        | 10,000 ms | Limits how frequently the same address is forwarded during discovery. A device unseen for 30 minutes qualifies for immediate rediscovery. Set to `0` to disable. |
| Watchdog check interval            | 10,000 ms | How often the scanner checks for a stall. Silence triggers recovery after 45 seconds for broad scans or 2 minutes for locked scans with targets.                  |
| Low-rate checks before restart     | 3         | Consecutive low-rate samples that trigger recovery during broad scans. Locked scans with targets use the silence timeout because a single device can send bursts. |

When either deduplication or discovery throttling is enabled, the proxy skips advertisements from devices with an active GATT connection. This leaves room for GATT responses on the same connection to Home Assistant.

When Android reports that Bluetooth is off, the proxy releases the Bluetooth links and drops the old scan registration. It requests a new scan when Bluetooth returns if a client is still subscribed. Clients need to reconnect to peripherals. The watchdog also retries when permissions return or Android misses a state update. A manual stop or a BLE connection setup pause prevents that retry.

Rapid screen changes, mode changes and reconnects can hit [Android’s scan frequency limit](https://developer.android.com/reference/android/bluetooth/le/ScanCallback#SCAN_FAILED_SCANNING_TOO_FREQUENTLY). After five starts in quick succession, the scanner may show **Starting** for up to about 30 seconds. It then uses the latest profile, targets and scan mode. Stopping the proxy or disconnecting the last subscriber cancels the pending start. On Android 7 and later, the proxy saves the last five start times locally when it can read the system boot count. This lets it respect the same limit after an app restart and discard the times after a reboot.

For fans and lights controlled by raw advertising packets, enable the optional `ble_adv` feature in **Integrations & logging**. [BLE advertisement proxy setup](BLE_ADV.md).

## Logs and crash reports

Open **Logs** to inspect runtime events. Select **Errors** to narrow the view to likely failures, or **GATT packets** to isolate notification traces. Use **All events** to return to the full stream. Pause the display to read a busy log while collection continues. The menu lets you wrap long lines, copy the log, or clear it. The runtime history holds up to 5,000 entries in memory.

To record the device address, handle and byte count for each GATT notification, open **Proxy configuration → Integrations & logging** and enable **Verbose GATT packet logs**. It is off by default. Ordinary GATT state changes are logged either way.

If the app exits unexpectedly, reopen **Logs** and open the previous abnormal exit report. Copy or save the report before clearing it. The app keeps the latest report in local storage excluded from Android backups. It limits report size and redacts common secrets and device or network addresses. Java and Kotlin exceptions are captured on all supported versions. On Android 11 and later, the report can also include Android’s recorded reason for an unresponsive app, native crash, initialization failure, or memory-related termination.

## Back up or restore settings

A normal in-place app update keeps the settings already saved on the phone. For a backup or a move to another phone, open **Settings → Configuration backup → Export configuration**. The suggested filename is `ha-mobile-ble-proxy-config.json`. It contains the proxy identity, ESPHome API key, scanner and network settings, advertisement filters, and managed devices.

The current JSON format uses `"schemaVersion": 1` and a `settings` object. To restore an older v1 export, choose **Import configuration**, review the summary, and confirm to replace the phone’s saved configuration. Missing optional fields take their defaults. For example, an older backup without `bleAdvProxyEnabled` keeps BLE ADV off. A legacy `VPN` discovery mode with no explicit transport order becomes **Preferred network order** with VPN first, then Wi-Fi and cellular. The importer rejects unsupported schema versions.

**Sharing a configuration in a bug report.** Keep the original backup private. In a separate copy, remove the real `espHomeApiEncryptionKey` and replace identifying names, MAC addresses, and filter patterns as needed. If someone needs to import the copy to reproduce an encrypted connection, substitute a fresh test-only 32-byte Base64 key. An empty or omitted key selects plaintext on import. Runtime logs and crash reports are available separately under **Logs**.
