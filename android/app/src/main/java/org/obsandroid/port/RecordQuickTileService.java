// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Android Quick Settings Tile to start/stop OBS local recording. */
public final class RecordQuickTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        ObsQuickTiles.syncFromNativeAsync(this);
        renderTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (ObsQuickTiles.executeOrLaunch(this, ObsQuickTiles.ACTION_TOGGLE_RECORD, ObsQuickTiles.ACTION_START_RECORD)) {
            ObsQuickTiles.sRecordingActive = !ObsQuickTiles.sRecordingActive;
            renderTile();
        }
    }

    private void renderTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean active = ObsQuickTiles.sRecordingActive;
        tile.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel(active ? "OBS Grabando" : "OBS Grabar");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.setSubtitle(active ? "Grabación activa" : "Hybrid MP4/MKV");
        }
        tile.updateTile();
    }
}
