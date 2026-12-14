package com.schulzcode.y2player.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.net.wifi.WifiManager
import android.provider.Settings
import com.schulzcode.y2player.diagnostics.Ev
import com.schulzcode.y2player.diagnostics.EventLog
import com.schulzcode.y2player.diagnostics.Sub

/**
 * Keeps Wi-Fi off the air while Bluetooth headphones are playing.
 *
 * The Y2's MT6582 shares one 2.4 GHz radio and antenna between Wi-Fi and
 * Bluetooth. Whenever Wi-Fi is switched on but not joined to a network, Android
 * scans for networks every 15 to 60 seconds, and each scan takes the radio away
 * from the headphones: the sound stutters, and weaker headphones drop the link
 * and reconnect. The card's log showed exactly that, eleven reconnections in four
 * minutes at that rhythm.
 *
 * Y2Player never uses the network, so when Bluetooth audio connects it switches
 * off an idle Wi-Fi and Android's "scanning always available". Wi-Fi that is
 * actually joined to a network is left alone. Both can be switched back on in
 * Android's settings; nothing turns them on again by itself.
 */
internal object WifiCoexistence {
    /** Settings.Global.WIFI_SCAN_ALWAYS_AVAILABLE, hidden on API 19. */
    private const val SCAN_ALWAYS_AVAILABLE = "wifi_scan_always_enabled"

    data class Outcome(
        val wifiWasOn: Boolean,
        val wifiJoined: Boolean,
        val scanAlwaysWasOn: Boolean,
        val wifiSwitchedOff: Boolean,
        val scanAlwaysSwitchedOff: Boolean
    )

    /** Pure decision, kept separate so it can be tested without Android. */
    fun shouldSwitchOffWifi(wifiOn: Boolean, joinedNetwork: Boolean): Boolean = wifiOn && !joinedNetwork

    /**
     * For headphones already connected when the app starts, which send no broadcast.
     * API 19 needs only BLUETOOTH, which the manifest holds; lint asks for API 31's
     * BLUETOOTH_CONNECT, as it does for BluetoothController.
     */
    @SuppressLint("MissingPermission")
    fun quietIfHeadphonesConnected(context: Context, eventLog: EventLog) {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        if (adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothAdapter.STATE_CONNECTED) {
            quietForBluetoothAudio(context, eventLog)
        }
    }

    fun quietForBluetoothAudio(context: Context, eventLog: EventLog): Outcome {
        val app = context.applicationContext
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiOn = runCatching { wifi?.isWifiEnabled == true }.getOrDefault(false)
        val joined = runCatching { (wifi?.connectionInfo?.networkId ?: -1) != -1 }.getOrDefault(false)
        val scanAlways = runCatching {
            Settings.Global.getInt(app.contentResolver, SCAN_ALWAYS_AVAILABLE, 0) == 1
        }.getOrDefault(false)

        val wifiOff = shouldSwitchOffWifi(wifiOn, joined) &&
            runCatching { wifi?.setWifiEnabled(false) == true }.getOrDefault(false)
        // Needs WRITE_SECURE_SETTINGS, which the priv-app install grants on KitKat.
        val scanOff = scanAlways && !joined && runCatching {
            Settings.Global.putInt(app.contentResolver, SCAN_ALWAYS_AVAILABLE, 0)
        }.getOrDefault(false)

        val outcome = Outcome(wifiOn, joined, scanAlways, wifiOff, scanOff)
        eventLog.info(
            Sub.BLUETOOTH, Ev.BT_OPERATION,
            "operation" to "wifi_quiet",
            "wifi_on" to wifiOn,
            "wifi_joined" to joined,
            "scan_always" to scanAlways,
            "wifi_switched_off" to wifiOff,
            "scan_always_switched_off" to scanOff
        )
        return outcome
    }
}
