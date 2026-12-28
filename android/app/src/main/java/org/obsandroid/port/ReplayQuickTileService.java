// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

/** Android Quick Settings Tile to save an instant Replay / Backtrack clip. */
public final class ReplayQuickTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        ObsQuickTiles.syncFromNativeAsync(this);
        renderTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (ObsQuickTiles.executeOrLaunch(this, ObsQuickTiles.ACTION_SAVE_REPLAY, ObsQuickTiles.ACTION_SAVE_REPLAY)) {
            Toast.makeText(getApplicationContext(), "Guardando Replay OBS...", Toast.LENGTH_SHORT).show();
        }
        renderTile();
    }

    private void renderTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean active = ObsQuickTiles.sReplayActive;
        tile.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel("OBS Replay");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.setSubtitle(active ? "Guardar clip" : "Activar / guardar");
        }
        tile.updateTile();
    }
}
