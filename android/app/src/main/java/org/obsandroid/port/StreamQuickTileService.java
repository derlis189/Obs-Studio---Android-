// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Android Quick Settings Tile to start/stop OBS live streaming. */
public final class StreamQuickTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        ObsQuickTiles.syncFromNativeAsync(this);
        renderTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (ObsQuickTiles.executeOrLaunch(this, ObsQuickTiles.ACTION_TOGGLE_STREAM, ObsQuickTiles.ACTION_START_STREAM)) {
            ObsQuickTiles.sStreamingActive = !ObsQuickTiles.sStreamingActive;
            renderTile();
        }
    }

    private void renderTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean active = ObsQuickTiles.sStreamingActive;
        tile.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel(active ? "OBS En Vivo" : "OBS Transmitir");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.setSubtitle(active ? "Transmitiendo" : "Toca para emitir");
        }
        tile.updateTile();
    }
}
