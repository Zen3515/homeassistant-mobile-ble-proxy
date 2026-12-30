# GATT Connection Context and Guidelines

*This document serves as a permanent architectural decision record regarding Android BLE Proxy GATT connections, specifically regarding Auto-Pairing, Service Discovery, and Device Stability.*

## The Problem: Strict Bluetooth Stacks (e.g. Kawasaki Motorcycles)
During the development and testing of the `ManagedTargetDevice` Auto-Pairing feature for `homeassistant-mobile-ble-proxy`, we encountered a persistent bug where certain Bluetooth devices (such as the Kawasaki motorcycle stack) would instantly drop the connection exactly when Home Assistant began communicating with them.

Logs revealed the device was intentionally terminating the link (`status=8` / `GATT_CONN_TIMEOUT` / `HCI_ERR_CONN_TIMEOUT`). Connecting with standard low-energy tools (like nRF Connect) did not reproduce the issue unless specific connection steps were taken.

## Resolved Follow-Up: Random Rideology Startup Failure
A later, separate issue looked similar from the outside but had a different root cause. The proxy successfully discovered all 4 Android-side services, yet Home Assistant sometimes built a truncated 3-service remote table and missed the final Kawasaki service `92faec07-c075-4b7c-a6c2-bbd1d1a150f5`. That caused startup notify resolution to fail randomly until repeated retries happened to work.

The final fix for that randomness was not another MTU or auto-pair tweak. It was protocol correctness:

- **Do not expose Android `instanceId` values as ESPHome GATT handles.** They are instance identifiers, not real ATT handles. The proxy now exports synthetic per-connection handles for services, characteristics, and descriptors.
- **Do not let the GATT `...GET_SERVICES_DONE_RESPONSE` overtake the last service payload.** Home Assistant stops collecting as soon as it sees the done marker. The proxy must send the full service payload and only then send the done marker in the same ordered path.

This resolved the "works after many retries" behavior for the Kawasaki / Rideology flow.

## Root Cause Analysis and Findings
The core issue stems from overlapping GATT operations triggered simultaneously by Home Assistant's native connection flow and Android's asynchronous BLE queue.

### 1. Concurrent `discoverServices()` calls crash Link Layers
When Home Assistant commands the proxy to connect to a device, the ESPHome API protocol natively schedules a `get_services` (Service Discovery) request for the node.
Simultaneously, our initial "Auto-Pairing" implementation was enthusiastically intercepting the connection event and calling `BluetoothGattProxyManager.requestPairing(...)`. 

**The Flaw:**
The original `requestPairing(...)` implementation was designed to *force* a secondary `discoverServices()` sweep if the target device was already bonded (as a fallback way to initialize the cache). This meant the Android OS was dispatching two concurrent `discoverServices()` sweeps while also negotiating the `MTU` size. Strict embedded BLE stacks (like Kawasaki's) could not handle these overlapping queue directives and panicked, tearing down the connection entirely.

### 2. Delaying the `MTU` Request breaks Android's AES Handshake
Our first attempted fix involved deferring the proxy's initial MTU request until *after* all Service Discoveries had finished. 
**This did not work.**
Deferring the MTU size negotiation on an already-bonded device interrupted Android's inherent low-level AES encryption handshake. Because the proxy connection is designed to transparently pass Home Assistant's API commands immediately, holding the MTU artificially backfired and caused Home Assistant to hit a startup-response timeout.

## The Architectural Solution: `createBondIfUnbonded`
The final, working solution requires the proxy to act passively regarding Service Discoveries while aggressively triggering the Android OS-level pairing intent.

- **MTU remains synchronous:** The proxy requests the required MTU immediately upon the `STATE_CONNECTED` callback. This fulfills Home Assistant's expectation and does not interrupt encryption handshakes.
- **Queued GATT traffic waits for the initial MTU result:** The proxy may request the MTU immediately, but it should not rush subsequent queued GATT operations ahead of that initial `onMtuChanged(...)` callback or a short timeout fallback. This keeps early CCCD writes and other traffic from racing Android's initial encrypted-link setup.
- **V3 connection readiness requires a local service table:** A prefer-cache request can report ready at link-up once the proxy has built its handle map from Android's local services. An empty local cache or a no-cache request requires discovery through the GATT queue after the initial MTU gate opens. Discovery gets up to 30 seconds from link-up before the proxy releases the slot. Legacy CONNECT still reports ready at link-up and can request services afterward.
- **Auto-pairing adds no extra service discovery:** The auto-pair path starts bonding at link-up. Explicit pairing continues to use the existing post-bond refresh path.
- **Safe Bonding Interception (`createBondIfUnbonded`):** The Auto-Pair interceptor in `EspHomeApiServer` now explicitly calls a restricted helper:
    1. It checks if the `BluetoothDevice` is currently `BOND_NONE`.
    2. If true, it calls `device.createBond()`. This naturally spawns the Android OS PIN/Pairing dialog while pausing standard GATT traffic, securing the link gracefully.
    3. If false (already bonded), it cleanly returns and *does nothing*. 

## Matter commissioning and connection retries

Some Android phones fail to establish a link while scanning. Use the device from the
latest scan when available to preserve its address type. After pausing a running scan,
wait 500 ms before connecting. Retry status 133 once after one second only if the
link was still connecting.

Both delays reserve a connection slot. A disconnect cancels the reservation for that
address, and proxy shutdown cancels all of them. Keep scanning paused across retries
and overlapping attempts. On link-up, request the MTU before releasing the scan pause.
Advertising may still hold a separate pause.

Register notifications locally with Android for every connection. For both v3 modes,
acknowledge registration immediately so the client can write the Client Characteristic
Configuration Descriptor (CCCD) once. A second write can cause a Matter device to
disconnect. For legacy connections the proxy writes the CCCD and acknowledges the
request after Android confirms the write.

## Guidelines for Future Contributors
1. **Use the serialized GATT queue for service discovery.** Run discovery during v3 connection setup when a fresh table is required or Android has no local table. Use the same queue for explicit services requests and post-bond refreshes.
2. **Never artificially delay the MTU Request if the connection state is marked as connected.**
3. **Do not let queued GATT operations outrun the initial MTU negotiation.** Start the MTU request immediately, then release the normal GATT queue after the MTU callback or a short timeout.
4. **Handle Bonding via `createBondIfUnbonded(address)`**. Do not use standard GATT interceptors to manage Android's bond state during active proxy sessions, as it creates race conditions.
5. **Verify synthetic handles before v3 cache reuse.** Compare the current attribute order and identities to the last table the running proxy offered for that address. A changed, unknown, or ambiguous layout gets a fresh range of synthetic handles. The proxy never allocates the same range to another table during the Android process lifetime, so an older handle still fails after another client refreshes. If Home Assistant keeps retrying with its old table, reload its ESPHome integration to refresh the client cache. Clients that persist caches across an Android process restart must request the current services.
6. **Emit the complete services response before the done marker without cross-coroutine reordering.** If `...GET_SERVICES_DONE_RESPONSE` can arrive early, Home Assistant may cache a truncated service table.
