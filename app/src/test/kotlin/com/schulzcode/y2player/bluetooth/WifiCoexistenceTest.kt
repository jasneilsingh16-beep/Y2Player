package com.schulzcode.y2player.bluetooth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiCoexistenceTest {
    @Test fun idleWifiIsSwitchedOffForBluetoothAudio() {
        assertTrue(WifiCoexistence.shouldSwitchOffWifi(wifiOn = true, joinedNetwork = false))
    }

    @Test fun wifiInUseIsLeftAlone() {
        assertFalse(WifiCoexistence.shouldSwitchOffWifi(wifiOn = true, joinedNetwork = true))
    }

    @Test fun wifiAlreadyOffNeedsNothing() {
        assertFalse(WifiCoexistence.shouldSwitchOffWifi(wifiOn = false, joinedNetwork = false))
    }
}
