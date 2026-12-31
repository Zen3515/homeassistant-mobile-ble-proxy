<img src="fastlane/metadata/android/en-US/images/icon.png" width="72" height="72" alt="">

# Home Assistant Mobile BLE Proxy

[![License](https://img.shields.io/github/license/zen3515/homeassistant-mobile-ble-proxy.svg?style=for-the-badge&color=yellow)](LICENSE)
[![Total GitHub release downloads](https://img.shields.io/github/downloads/zen3515/homeassistant-mobile-ble-proxy/total?style=for-the-badge&logo=appveyor)][releases]

Extend Home Assistant’s Bluetooth range with an Android phone. Leave the phone near your BLE devices and Home Assistant can pick up their broadcasts and connect to them over your network using its ESPHome integration.

**[Download the Android APK][releases]** · **[Install with Obtainium][obtainium]**

## Get connected

You’ll need a Bluetooth LE phone running Android 5.0 or later and a network connection between the phone and Home Assistant. On Android 5 and 6, use the dashboard to start or stop the proxy. Android 7 and later also offer a Quick Settings tile.

If a release APK requires Android 7, you can use Android 5 or 6 with a [build from this revision](docs/BUILD.md#build-locally).

1. Install the APK, turn on Bluetooth, and grant the requested permissions. On Android 6 and later, allow unrestricted battery use for continuous operation.
2. Open **Overview** and start the proxy. The persistent Android notification shows the service is running.
3. In Home Assistant, open **Settings → Devices & services** and configure the discovered ESPHome device. To add it manually, choose **Add integration → ESPHome** and enter the phone’s IP address and port `6053`.
4. When Home Assistant asks for the encryption key, open **Overview → Connection details → Copy encryption key** on the phone and enter it in Home Assistant. The client count in **Overview** shows when Home Assistant connects.

**Using a spare phone with its screen off?** Save the devices you want to keep scanning before you lock it. Android can suspend broad discovery when the screen turns off. [Set up lock-screen scanning](docs/CONFIGURATION.md#scan-while-the-phone-is-locked).

## Inside the app

<table>
  <tr>
    <td><a href="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" alt="Overview in light mode, showing the running proxy and Home Assistant connection shortcut"></a></td>
    <td><a href="fastlane/metadata/android/en-US/images/phoneScreenshots/3.png"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.png" alt="Logs in dark mode, showing timestamped events from a running proxy"></a></td>
    <td><a href="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" alt="Proxy configuration in dark mode, with sections for networking, scanning, and devices"></a></td>
  </tr>
</table>

## Guides

| I want to…                                                                         | Guide                                                                  |
| ---------------------------------------------------------------------------------- | ---------------------------------------------------------------------- |
| Configure the network, learn targets, or pair a device that requires a PIN         | [Proxy configuration](docs/CONFIGURATION.md)                           |
| Read runtime logs or retrieve a crash report                                       | [Logs and crash reports](docs/CONFIGURATION.md#logs-and-crash-reports) |
| Control a FanLamp Pro, LampSmart Pro, or another supported advertising-only device | [Set up the BLE advertisement proxy](docs/BLE_ADV.md)                  |
| Build the APK or publish a signed release                                          | [Build and release](docs/BUILD.md)                                     |
| Understand service discovery and pairing on strict BLE devices                     | [GATT connection design notes](docs/GATT_CONNECTION_GUIDELINES.md)     |

[Home Assistant’s ESPHome integration guide](https://www.home-assistant.io/integrations/esphome/)

[releases]: https://github.com/Zen3515/homeassistant-mobile-ble-proxy/releases
[obtainium]: https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fapp%2F%7B%22id%22%3A%22com.zen3515.homeassistant_mobile_ble_proxy%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fzen3515%2Fhomeassistant-mobile-ble-proxy%22%2C%22author%22%3A%22Zen3515%22%2C%22name%22%3A%22HA%20Mobile%20BLE%20Proxy%22%2C%22additionalSettings%22%3A%22%7B%5C%22apkFilterRegEx%5C%22%3A%5C%22homeassistant-mobile-ble-proxy-v.%2A-release%5C%5C%5C%5C.apk%5C%22%2C%5C%22versionExtractionRegEx%5C%22%3A%5C%22v%28.%2B%29%5C%22%7D%22%7D
