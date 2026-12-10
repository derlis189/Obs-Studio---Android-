// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;

/** Owns the process communication route while the explicitly selected BT microphone is active. */
final class BluetoothMicRoute implements AutoCloseable {
    private static AudioManager owner;
    private static int users, oldMode, selectedId;
    private static AudioDeviceInfo previousDevice;
    private boolean closed;

    static boolean isBluetooth(AudioDeviceInfo device) {
        return device != null && (device.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            || device.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET);
    }

    static synchronized BluetoothMicRoute acquire(AudioManager manager, AudioDeviceInfo preferred) {
        if (!isBluetooth(preferred)) return null;
        if (users > 0) {
            if (selectedId != preferred.getId()) throw new IllegalStateException("Otro micrófono Bluetooth ya está en uso");
            ++users; return new BluetoothMicRoute();
        }
        oldMode = manager.getMode(); owner = manager; selectedId = preferred.getId();
        try {
            if (Build.VERSION.SDK_INT >= 31) previousDevice = manager.getCommunicationDevice();
            manager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            if (Build.VERSION.SDK_INT >= 31) {
                AudioDeviceInfo target = null;
                for (AudioDeviceInfo device : manager.getAvailableCommunicationDevices()) {
                    if (device.getType() != preferred.getType()) continue;
                    if (device.getId() == preferred.getId() || (!preferred.getAddress().isEmpty()
                            && preferred.getAddress().equals(device.getAddress()))) { target = device; break; }
                    if (target == null && device.getProductName().equals(preferred.getProductName())) target = device;
                }
                if (target == null || !manager.setCommunicationDevice(target))
                    throw new IllegalStateException("Android no pudo activar el micrófono Bluetooth seleccionado");
            } else {
                manager.startBluetoothSco(); manager.setBluetoothScoOn(true);
            }
            users = 1; return new BluetoothMicRoute();
        } catch (RuntimeException error) { restore(); throw error; }
    }

    private static void restore() {
        if (owner == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                if (previousDevice != null) owner.setCommunicationDevice(previousDevice); else owner.clearCommunicationDevice();
            } else { owner.setBluetoothScoOn(false); owner.stopBluetoothSco(); }
            owner.setMode(oldMode);
        } finally { owner = null; previousDevice = null; users = 0; selectedId = 0; }
    }

    @Override public void close() {
        synchronized (BluetoothMicRoute.class) { if (!closed) { closed = true; if (--users == 0) restore(); } }
    }
    private BluetoothMicRoute() {}
}
